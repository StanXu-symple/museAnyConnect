package com.muse.connect.security;

import com.muse.connect.constant.SecurityConstants;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于有界 JVM 内存的按 IP 认证失败计数与临时锁定守卫。
 * 可独立复用于管理员登录（/login）与机器 API 鉴权（/api/**），防止暴力破解并避免两套通道互相误伤。
 */
public class IpFailureLockoutGuard {

    private static final int MAX_TRACKED_IPS = 1024;

    private final int maxFailedAttempts;
    private final Duration lockoutDuration;
    private final ConcurrentHashMap<String, FailureState> failuresByIp = new ConcurrentHashMap<>();

    public IpFailureLockoutGuard(int maxFailedAttempts, Duration lockoutDuration) {
        this.maxFailedAttempts = Math.max(1, maxFailedAttempts);
        this.lockoutDuration = lockoutDuration == null || lockoutDuration.isNegative() || lockoutDuration.isZero()
                ? Duration.ofMinutes(15)
                : lockoutDuration;
    }

    /** 查询指定 IP 当前剩余锁定秒数；未锁定返回 0 */
    public long getLockoutRemainingSeconds(String clientIp) {
        String ipKey = normalizeIp(clientIp);
        FailureState state = failuresByIp.get(ipKey);
        if (state == null || state.lockedUntil == null) {
            return 0;
        }
        Instant now = Instant.now();
        if (now.isBefore(state.lockedUntil)) {
            return Math.max(1, Duration.between(now, state.lockedUntil).getSeconds());
        }
        failuresByIp.remove(ipKey, state);
        return 0;
    }

    /** 记录一次失败尝试；若触发锁定则返回剩余锁定秒数，否则返回 0 */
    public LockoutOutcome recordFailure(String clientIp) {
        String ipKey = normalizeIp(clientIp);
        Instant now = Instant.now();

        if (failuresByIp.size() >= MAX_TRACKED_IPS && !failuresByIp.containsKey(ipKey)) {
            failuresByIp.entrySet().removeIf(e -> e.getValue().isStale(now, lockoutDuration));
            if (failuresByIp.size() >= MAX_TRACKED_IPS) {
                failuresByIp.entrySet().stream()
                        .min(Comparator.comparing(e -> e.getValue().lastAttempt))
                        .ifPresent(oldest -> failuresByIp.remove(oldest.getKey(), oldest.getValue()));
            }
        }

        FailureState updated = failuresByIp.compute(ipKey, (k, existing) -> {
            if (existing == null || existing.isStale(now, lockoutDuration)) {
                return createState(1, now);
            }
            return createState(existing.attempts + 1, now);
        });

        if (updated != null && updated.lockedUntil != null && now.isBefore(updated.lockedUntil)) {
            long remaining = Math.max(1, Duration.between(now, updated.lockedUntil).getSeconds());
            return new LockoutOutcome(true, updated.attempts, remaining);
        }
        return new LockoutOutcome(false, updated != null ? updated.attempts : 1, 0);
    }

    /** 认证成功后清除该 IP 的失败计数 */
    public void reset(String clientIp) {
        failuresByIp.remove(normalizeIp(clientIp));
    }

    private FailureState createState(int attempts, Instant now) {
        Instant lockedUntil = attempts >= maxFailedAttempts ? now.plus(lockoutDuration) : null;
        return new FailureState(attempts, now, lockedUntil);
    }

    private String normalizeIp(String clientIp) {
        return StringUtils.hasText(clientIp) ? clientIp.trim() : SecurityConstants.UNKNOWN_CLIENT_IP;
    }

    /** 单次失败记录结果 */
    public record LockoutOutcome(boolean locked, int attempts, long retryAfterSeconds) {}

    private static final class FailureState {
        final int attempts;
        final Instant lastAttempt;
        final Instant lockedUntil;

        FailureState(int attempts, Instant lastAttempt, Instant lockedUntil) {
            this.attempts = attempts;
            this.lastAttempt = lastAttempt;
            this.lockedUntil = lockedUntil;
        }

        boolean isStale(Instant now, Duration window) {
            if (lockedUntil != null) {
                return !now.isBefore(lockedUntil);
            }
            return now.isAfter(lastAttempt.plus(window));
        }
    }
}
