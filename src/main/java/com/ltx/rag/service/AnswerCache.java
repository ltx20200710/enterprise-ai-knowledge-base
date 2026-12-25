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
import java.util.Set;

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

    private record Entry(AnswerEngine.Generated generated, long expiresAt) {}

    private final Map<String, Entry> local = new LinkedHashMap<>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final boolean redisEnabled;
    private final ObjectMapper mapper = new ObjectMapper();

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
            Entry entry = local.get(key);
            if (entry == null) return null;
            if (entry.expiresAt() <= System.currentTimeMillis()) {
                local.remove(key);
                return null;
            }
            return entry.generated();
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
            local.put(key, new Entry(generated, System.currentTimeMillis() + TTL_MS));
        }
    }

    /** 全量失效（文档入库成功/删除后调用）。 */
    public void clear() {
        synchronized (local) { local.clear(); }
        StringRedisTemplate redis = redis();
        if (redis != null) {
            try {
                Set<String> keys = redis.keys(REDIS_PREFIX + "*");
                if (keys != null && !keys.isEmpty()) redis.delete(keys);
            } catch (Exception e) {
                log.warn("Redis 问答缓存清理失败: {}", e.getMessage());
            }
        }
    }

    /** 测试观察用：本地缓存条数。 */
    public int localSize() {
        synchronized (local) { return local.size(); }
    }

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
