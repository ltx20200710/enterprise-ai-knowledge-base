package com.ltx.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.core.AnswerEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 问答缓存：相同问题（key 含权限维度）10 分钟内复用生成结果，省模型成本。
 * - local：进程内有界 LRU（500 条，LinkedHashMap access-order + 同步），不无界增长；
 * - prod 打开 rag.cache.redis=true 后走 StringRedisTemplate（JSON 序列化，TTL 10 分钟），
 *   Redis 不可用时 warn 并降级本地缓存，不影响问答可用性。
 * 文档入库成功/删除后 clear() 全量失效，避免答旧内容。
 */
@Component
public class AnswerCache {
    private static final Logger log = LoggerFactory.getLogger(AnswerCache.class);
    static final int MAX_ENTRIES = 500;
    private static final long TTL_MS = 10 * 60_000;
    private static final String REDIS_PREFIX = "rag:answer:";

    private record CacheItem(AnswerEngine.Generated generated, long expiresAt) {}

    private final Map<String, CacheItem> local = new LinkedHashMap<>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CacheItem> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private static final ObjectMapper mapper = new ObjectMapper();
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final boolean redisEnabled;

    public AnswerCache(ObjectProvider<StringRedisTemplate> redisProvider,
                       @Value("${rag.cache.redis:false}") boolean redisEnabled) {
        this.redisProvider = redisProvider;
        this.redisEnabled = redisEnabled;
    }

    public AnswerEngine.Generated get(String key) {
        StringRedisTemplate redis = redis();
        if (redis != null) {
            try {
                String json = redis.opsForValue().get(REDIS_PREFIX + sha256(key));
                if (json != null) return mapper.readValue(json, AnswerEngine.Generated.class);
                return null;
            } catch (Exception e) {
                log.warn("Redis 问答缓存读取失败，降级本地缓存: {}", e.getMessage());
            }
        }
        synchronized (local) {
            CacheItem item = local.get(key);
            if (item == null) return null;
            if (item.expiresAt() <= System.currentTimeMillis()) {
                local.remove(key);
                return null;
            }
            return item.generated();
        }
    }

    public void put(String key, AnswerEngine.Generated generated) {
        StringRedisTemplate redis = redis();
        if (redis != null) {
            try {
                redis.opsForValue().set(REDIS_PREFIX + sha256(key),
                        mapper.writeValueAsString(generated), Duration.ofMillis(TTL_MS));
                return;
            } catch (Exception e) {
                log.warn("Redis 问答缓存写入失败，降级本地缓存: {}", e.getMessage());
            }
        }
        synchronized (local) {
            local.put(key, new CacheItem(generated, System.currentTimeMillis() + TTL_MS));
        }
    }

    /** 全量失效（文档入库成功/删除后调用）：Redis 侧使用非阻塞 SCAN 分批删除，避免 KEYS 阻塞主线程。 */
    public void clear() {
        synchronized (local) { local.clear(); }
        StringRedisTemplate redis = redis();
        if (redis != null) {
            try {
                var options = org.springframework.data.redis.core.ScanOptions.scanOptions()
                        .match(REDIS_PREFIX + "*").count(200).build();
                java.util.List<String> batch = new java.util.ArrayList<>();
                try (var cursor = redis.scan(options)) {
                    while (cursor.hasNext()) {
                        batch.add(cursor.next());
                        if (batch.size() >= 200) {
                            redis.delete(batch);
                            batch.clear();
                        }
                    }
                }
                if (!batch.isEmpty()) redis.delete(batch);
            } catch (Exception e) {
                log.warn("Redis 问答缓存清理失败: {}", e.getMessage());
            }
        }
    }

    /** 测试观察用：本地缓存条数。 */
    public int localSize() {
        synchronized (local) { return local.size(); }
    }

    public String mode() { return redis() != null ? "redis-scan" : "local-lru"; }

    private volatile boolean redisMissingWarned = false;

    private StringRedisTemplate redis() {
        if (!redisEnabled) return null;
        try {
            StringRedisTemplate template = redisProvider.getIfAvailable();
            if (template == null && !redisMissingWarned) {
                redisMissingWarned = true;
                log.warn("rag.cache.redis=true 但 StringRedisTemplate 不可用（自动配置被排除？），问答缓存降级本地");
            }
            return template;
        } catch (Exception e) {
            log.warn("Redis 模板不可用，问答缓存走本地: {}", e.getMessage());
            return null;
        }
    }

    private static String sha256(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
