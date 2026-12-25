package com.ltx.rag.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 滑动窗口限流：
 * - prod 打开 rag.rate.redis=true 且 Redis 可用时，通过 Redis ZSET Lua 脚本（lua/rate_limit.lua）
 *   实现多实例共享滑动窗口配额，消除固定窗口边界突刺；Redis 故障时自动降级本地原子滑窗；
 * - local 使用进程内 ConcurrentHashMap.compute 原子滑动窗口，与 Redis Lua 语义一致。
 * 问答 30 次/分钟/用户、MCP 60 次/分钟/用户、登录失败 5 次/5 分钟（IP+账号）。
 */
@Component
public class RateLimiter {
    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    private static final long MAX_WINDOW_MS = 3_600_000;
    private static final String REDIS_PREFIX = "rag:rl:";

    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private final AtomicBoolean purging = new AtomicBoolean(false);
    private volatile long lastPurgeAt = 0;

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final boolean redisEnabled;
    private final DefaultRedisScript<Long> luaScript;

    /** 供单元测试直接 new RateLimiter() 使用（纯本地模式）。 */
    public RateLimiter() {
        this(null, false);
    }

    @Autowired
    public RateLimiter(ObjectProvider<StringRedisTemplate> redisProvider,
                       @Value("${rag.rate.redis:false}") boolean redisEnabled) {
        this.redisProvider = redisProvider;
        this.redisEnabled = redisEnabled;
        DefaultRedisScript<Long> s = new DefaultRedisScript<>();
        s.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/rate_limit.lua")));
        s.setResultType(Long.class);
        this.luaScript = s;
    }

    public String mode() { return redis() != null ? "redis-lua-sliding" : "local-atomic"; }

    /** 尝试占用一次配额（默认 1 分钟窗口）；超限返回 false。 */
    public boolean tryAcquire(String key, int limitPerMinute) {
        return tryAcquire(key, limitPerMinute, 60_000);
    }

    public boolean tryAcquire(String key, int limit, long windowMs) {
        StringRedisTemplate r = redis();
        if (r != null) {
            try {
                long now = System.currentTimeMillis();
                String member = now + ":" + UUID.randomUUID();
                Long ok = r.execute(luaScript, List.of(REDIS_PREFIX + key),
                        String.valueOf(limit), String.valueOf(windowMs), String.valueOf(now), member);
                if (ok != null) return ok == 1L;
            } catch (Exception e) {
                log.warn("Redis 滑动窗口限流失败，降级本地限流: {}", e.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        maybePurge(now);
        boolean[] allowed = {false};
        windows.compute(key, (k, q) -> {
            Deque<Long> deque = q == null ? new ArrayDeque<>() : q;
            prune(deque, now, windowMs);
            if (deque.size() < limit) {
                deque.addLast(now);
                allowed[0] = true;
            }
            return deque.isEmpty() ? null : deque;
        });
        return allowed[0];
    }

    /** 只查当前窗口内计数（登录锁定判断用，不占用配额）。 */
    public int count(String key, long windowMs) {
        StringRedisTemplate r = redis();
        if (r != null) {
            try {
                long now = System.currentTimeMillis();
                String rk = REDIS_PREFIX + key;
                r.opsForZSet().removeRangeByScore(rk, 0, now - windowMs);
                Long c = r.opsForZSet().zCard(rk);
                return c == null ? 0 : c.intValue();
            } catch (Exception e) {
                log.warn("Redis 限流计数读取失败，降级本地计数: {}", e.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        int[] size = {0};
        windows.computeIfPresent(key, (k, deque) -> {
            prune(deque, now, windowMs);
            size[0] = deque.size();
            return deque.isEmpty() ? null : deque;
        });
        return size[0];
    }

    /** 记录一次事件（登录失败计数用）。 */
    public void record(String key) {
        StringRedisTemplate r = redis();
        if (r != null) {
            try {
                long now = System.currentTimeMillis();
                String rk = REDIS_PREFIX + key;
                r.opsForZSet().add(rk, now + ":" + UUID.randomUUID(), now);
                r.expire(rk, Duration.ofMillis(MAX_WINDOW_MS));
                return;
            } catch (Exception e) {
                log.warn("Redis 限流事件记录失败，降级本地记录: {}", e.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        maybePurge(now);
        windows.compute(key, (k, q) -> {
            Deque<Long> deque = q == null ? new ArrayDeque<>() : q;
            prune(deque, now, MAX_WINDOW_MS);
            deque.addLast(now);
            return deque;
        });
    }

    public void reset(String key) {
        windows.remove(key);
        StringRedisTemplate r = redis();
        if (r != null) {
            try { r.delete(REDIS_PREFIX + key); }
            catch (Exception e) { log.warn("Redis 限流重置失败: {}", e.getMessage()); }
        }
    }

    /** 测试/运维观察用：当前本地窗口 key 数。 */
    public int windowCount() { return windows.size(); }

    private StringRedisTemplate redis() {
        if (!redisEnabled || redisProvider == null) return null;
        try {
            return redisProvider.getIfAvailable();
        } catch (Exception e) {
            return null;
        }
    }

    private void prune(Deque<Long> q, long now, long windowMs) {
        while (!q.isEmpty() && now - q.peekFirst() >= windowMs) q.pollFirst();
    }

    /** 每分钟最多由单个线程执行一次过期窗口清理；删除与写入均在桶级 compute 内完成，无竞态。 */
    private void maybePurge(long now) {
        if (windows.size() < 512 || now - lastPurgeAt < 60_000) return;
        if (!purging.compareAndSet(false, true)) return;
        try {
            lastPurgeAt = now;
            for (String key : windows.keySet()) {
                windows.computeIfPresent(key, (k, deque) -> {
                    prune(deque, now, MAX_WINDOW_MS);
                    return deque.isEmpty() ? null : deque;
                });
            }
        } finally {
            purging.set(false);
        }
    }
}
