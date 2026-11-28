package com.muse.connect.security;

import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 纯 JDK 17 实现的有界内存令牌桶速率限制器（零外部依赖）。
 * 使用单调时钟 {@link System#nanoTime()} 规避系统校时跳变，并严格限制最大活跃桶数量防止内存膨胀。
 */
public class TokenBucketRateLimiter {

    private static final int MAX_BUCKETS = 2048;
    private static final long STALE_BUCKET_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final double NANOS_PER_MINUTE = TimeUnit.MINUTES.toNanos(1);

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * 尝试从指定桶消费 1 个令牌。
     *
     * @param bucketKey   桶标识（如按密钥 ID 或来源 IP）
     * @param rpm         每分钟允许的请求数上限
     * @param burstSize   令牌桶突发容量（自动保证至少为 1 且不大于 rpm）
     * @return 限流判决结果
     */
    public RateLimitDecision tryConsume(String bucketKey, int rpm, int burstSize) {
        int safeRpm = Math.max(1, rpm);
        int capacity = Math.max(1, Math.min(safeRpm, Math.max(1, burstSize)));
        long now = System.nanoTime();

        evictIfNeeded(bucketKey, now);

        Bucket bucket = buckets.computeIfAbsent(bucketKey, k -> new Bucket(capacity, now));
        return bucket.tryConsume(safeRpm, capacity, now);
    }

    /** 清理全部限流状态（主要用于测试隔离） */
    public void clear() {
        buckets.clear();
    }

    private void evictIfNeeded(String bucketKey, long now) {
        if (buckets.size() < MAX_BUCKETS || buckets.containsKey(bucketKey)) {
            return;
        }
        buckets.entrySet().removeIf(entry -> (now - entry.getValue().lastAccessNanos()) > STALE_BUCKET_NANOS);
        if (buckets.size() >= MAX_BUCKETS) {
            buckets.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().lastAccessNanos()))
                    .ifPresent(oldest -> buckets.remove(oldest.getKey(), oldest.getValue()));
        }
    }

    /** 限流判决结果 */
    public record RateLimitDecision(boolean allowed, int limitRpm, int remaining, long retryAfterSeconds) {}

    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;
        private volatile long lastAccessNanos;

        Bucket(int initialCapacity, long nowNanos) {
            this.tokens = initialCapacity;
            this.lastRefillNanos = nowNanos;
            this.lastAccessNanos = nowNanos;
        }

        long lastAccessNanos() {
            return lastAccessNanos;
        }

        synchronized RateLimitDecision tryConsume(int rpm, int capacity, long nowNanos) {
            long elapsedNanos = Math.max(0L, nowNanos - lastRefillNanos);
            double tokensPerNano = rpm / NANOS_PER_MINUTE;
            if (elapsedNanos > 0L) {
                tokens = Math.min(capacity, tokens + elapsedNanos * tokensPerNano);
                lastRefillNanos = nowNanos;
            }
            lastAccessNanos = nowNanos;

            if (tokens >= 1.0d) {
                tokens -= 1.0d;
                return new RateLimitDecision(true, rpm, (int) Math.floor(tokens), 0L);
            }

            double missing = 1.0d - tokens;
            double waitNanos = missing / tokensPerNano;
            long retryAfterSec = Math.max(1L, (long) Math.ceil(waitNanos / 1_000_000_000.0d));
            return new RateLimitDecision(false, rpm, 0, retryAfterSec);
        }
    }
}
