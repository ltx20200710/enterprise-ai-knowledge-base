package com.ltx.rag.service;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 滑动窗口限流（进程内实现，local 使用；prod 可迁移到 Redis 计数，接口不变）。
 * 问答 30 次/分钟/用户、MCP 60 次/分钟/用户、登录失败 5 次/5 分钟（IP+账号），阈值见 application.yml。
 * 过期窗口定期清理，key 数量不随历史访问无界增长。
 */
@Component
public class RateLimiter {
    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private volatile long lastPurgeAt = 0;

    /** 尝试占用一次配额（默认 1 分钟窗口）；超限返回 false。 */
    public boolean tryAcquire(String key, int limitPerMinute) {
        return tryAcquire(key, limitPerMinute, 60_000);
    }

    public boolean tryAcquire(String key, int limit, long windowMs) {
        long now = System.currentTimeMillis();
        maybePurge(now);
        Deque<Long> q = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q, now, windowMs);
            if (q.size() >= limit) return false;
            q.addLast(now);
            return true;
        }
    }

    /** 只查当前窗口内计数（登录锁定判断用，不占用配额）。 */
    public int count(String key, long windowMs) {
        Deque<Long> q = windows.get(key);
        if (q == null) return 0;
        long now = System.currentTimeMillis();
        synchronized (q) {
            prune(q, now, windowMs);
            return q.size();
        }
    }

    /** 记录一次事件（登录失败计数用）。 */
    public void record(String key) {
        long now = System.currentTimeMillis();
        maybePurge(now);
        Deque<Long> q = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q, now, 3_600_000);
            q.addLast(now);
        }
    }

    public void reset(String key) { windows.remove(key); }

    /** 测试/运维观察用：当前窗口 key 数。 */
    public int windowCount() { return windows.size(); }

    private void prune(Deque<Long> q, long now, long windowMs) {
        while (!q.isEmpty() && now - q.peekFirst() >= windowMs) q.pollFirst();
    }

    /** 每分钟最多全量清理一次：删掉最后事件已过期（>1 小时）的窗口。 */
    private void maybePurge(long now) {
        if (windows.size() < 512 || now - lastPurgeAt < 60_000) return;
        lastPurgeAt = now;
        windows.entrySet().removeIf(e -> {
            Deque<Long> q = e.getValue();
            synchronized (q) {
                prune(q, now, 3_600_000);
                return q.isEmpty();
            }
        });
    }
}
