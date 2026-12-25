package com.ltx.rag.service;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 滑动窗口限流（进程内实现，local 使用；prod 可迁移到 Redis 计数，接口不变）。
 * 问答 30 次/分钟/用户、MCP 60 次/分钟/用户、登录失败 5 次/5 分钟（IP+账号），阈值见 application.yml。
 * 全部读写与过期清理统一走 ConcurrentHashMap.compute 原子执行，避免清理与写入竞态绕过限流。
 */
@Component
public class RateLimiter {
    private static final long MAX_WINDOW_MS = 3_600_000;
    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private final AtomicBoolean purging = new AtomicBoolean(false);
    private volatile long lastPurgeAt = 0;

    /** 尝试占用一次配额（默认 1 分钟窗口）；超限返回 false。 */
    public boolean tryAcquire(String key, int limitPerMinute) {
        return tryAcquire(key, limitPerMinute, 60_000);
    }

    public boolean tryAcquire(String key, int limit, long windowMs) {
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
        long now = System.currentTimeMillis();
        maybePurge(now);
        windows.compute(key, (k, q) -> {
            Deque<Long> deque = q == null ? new ArrayDeque<>() : q;
            prune(deque, now, MAX_WINDOW_MS);
            deque.addLast(now);
            return deque;
        });
    }

    public void reset(String key) { windows.remove(key); }

    /** 测试/运维观察用：当前窗口 key 数。 */
    public int windowCount() { return windows.size(); }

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
