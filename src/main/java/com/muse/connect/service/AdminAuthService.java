package com.muse.connect.service;

import com.muse.connect.config.AuthProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.security.IpFailureLockoutGuard;
import com.muse.connect.security.IpFailureLockoutGuard.LockoutOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于数据卷初始化凭据文件的内存管理员认证服务。
 * 启动时从 {@link BootstrapCredentialsManager} 读取凭据并立即派生为 PBKDF2-HMAC-SHA256 内存摘要（清除明文），
 * 搭配有界会话存储、CSRF 令牌与按 IP 防爆破锁定，不向 SQLite 写入任何会话状态。
 */
@Service
public class AdminAuthService {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthService.class);

    public static final int DEFAULT_PBKDF2_ITERATIONS = 120_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;

    private final SecureRandom secureRandom = new SecureRandom();
    private final AuthProperties properties;
    private final boolean enabled;
    private final String adminUsername;
    private final int pbkdf2Iterations;
    private final byte[] passwordSalt;
    private final byte[] passwordHash;

    private final ConcurrentHashMap<String, AdminSession> sessions = new ConcurrentHashMap<>();
    private final IpFailureLockoutGuard loginFailureGuard;

    public AdminAuthService(AuthProperties properties, BootstrapCredentialsManager credentialsManager) {
        this.properties = properties;
        this.loginFailureGuard = new IpFailureLockoutGuard(
                properties.getMaxFailedAttempts(),
                Duration.ofMinutes(properties.getLockoutMinutes())
        );

        this.adminUsername = credentialsManager.getAdminUsername();
        String plainPassword = credentialsManager.consumeAdminPassword();
        if (!StringUtils.hasText(plainPassword)) {
            throw new IllegalStateException(
                    ExceptionMessageConstants.INIT_CREDENTIALS_PASSWORD_MISSING_PREFIX
                            + credentialsManager.getCredentialsFilePath()
            );
        }

        byte[] salt = randomBytes(SALT_BYTES);
        this.pbkdf2Iterations = DEFAULT_PBKDF2_ITERATIONS;
        this.passwordSalt = salt;
        this.passwordHash = deriveKey(plainPassword.toCharArray(), salt, DEFAULT_PBKDF2_ITERATIONS);
        this.enabled = true;
        log.info(
                LogMessageConstants.AUTH_ENABLED_IN_MEMORY_HASH,
                adminUsername,
                credentialsManager.getCredentialsFilePath()
        );
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isAllowRawExport() {
        return properties.isAllowRawExport();
    }

    public boolean isForceSecureCookie() {
        return properties.isForceSecureCookie();
    }

    public Duration getSessionTtl() {
        return Duration.ofMinutes(properties.getSessionTtlMinutes());
    }

    public Duration getRememberMeTtl() {
        return Duration.ofDays(properties.getRememberMeDays());
    }

    public int activeSessionCount() {
        purgeExpiredSessions(Instant.now());
        return sessions.size();
    }

    public long getLockoutRemainingSeconds(String clientIp) {
        if (!enabled || !StringUtils.hasText(clientIp)) {
            return 0;
        }
        return loginFailureGuard.getLockoutRemainingSeconds(clientIp);
    }

    public AuthResult authenticate(String username, String password, String clientIp) {
        return authenticate(username, password, clientIp, false);
    }

    public AuthResult authenticate(String username, String password, String clientIp, boolean rememberMe) {
        if (!enabled) {
            return AuthResult.invalid();
        }
        String ipKey = StringUtils.hasText(clientIp) ? clientIp.trim() : SecurityConstants.UNKNOWN_CLIENT_IP;
        long lockedSeconds = getLockoutRemainingSeconds(ipKey);
        if (lockedSeconds > 0) {
            return AuthResult.locked(lockedSeconds);
        }

        String candidateUser = username == null ? RouteConstants.EMPTY : username.trim();
        char[] candidatePass = password == null ? new char[0] : password.toCharArray();

        // 即使用户名不匹配也始终执行 PBKDF2 计算，防止时序侧信道攻击
        byte[] derived = deriveKey(candidatePass, passwordSalt, pbkdf2Iterations);
        boolean userMatch = constantTimeEquals(adminUsername, candidateUser);
        boolean passMatch = MessageDigest.isEqual(passwordHash, derived);

        if (userMatch && passMatch) {
            loginFailureGuard.reset(ipKey);
            AdminSession session = createSession(adminUsername, rememberMe);
            return AuthResult.success(session);
        }

        LockoutOutcome outcome = loginFailureGuard.recordFailure(ipKey);
        if (outcome.locked()) {
            log.warn(LogMessageConstants.AUTH_IP_LOCKED_WARN, ipKey, outcome.attempts());
            return AuthResult.locked(outcome.retryAfterSeconds());
        }
        return AuthResult.invalid();
    }

    public Optional<AdminSession> resolveSession(String sessionId) {
        if (!enabled || !StringUtils.hasText(sessionId)) {
            return Optional.empty();
        }
        AdminSession session = sessions.get(sessionId);
        if (session == null) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        if (session.isExpired(now)) {
            sessions.remove(sessionId, session);
            return Optional.empty();
        }
        Duration activeTtl = session.rememberMe() ? getRememberMeTtl() : getSessionTtl();
        session.touch(now, activeTtl);
        return Optional.of(session);
    }

    public void invalidateSession(String sessionId) {
        if (StringUtils.hasText(sessionId)) {
            sessions.remove(sessionId);
        }
    }

    public boolean verifyCsrf(AdminSession session, String providedToken) {
        if (session == null || !StringUtils.hasText(providedToken)) {
            return false;
        }
        return constantTimeEquals(session.csrfToken(), providedToken.trim());
    }

    private AdminSession createSession(String username, boolean rememberMe) {
        Instant now = Instant.now();
        purgeExpiredSessions(now);
        evictOldestIfAtCapacity();

        Duration ttl;
        Duration absoluteTtl;
        if (rememberMe) {
            Duration rememberTtl = getRememberMeTtl();
            Duration baseTtl = getSessionTtl();
            ttl = rememberTtl.compareTo(baseTtl) >= 0 ? rememberTtl : baseTtl;
            absoluteTtl = ttl;
        } else {
            ttl = getSessionTtl();
            absoluteTtl = ttl.multipliedBy(2);
            if (absoluteTtl.compareTo(Duration.ofHours(24)) < 0) {
                absoluteTtl = Duration.ofHours(24);
            }
        }

        String id = randomUrlToken(32);
        String csrf = randomUrlToken(32);
        AdminSession session = new AdminSession(
                id,
                username,
                csrf,
                now,
                now.plus(absoluteTtl),
                new AtomicReference<>(now.plus(ttl)),
                rememberMe
        );
        sessions.put(id, session);
        return session;
    }

    private void purgeExpiredSessions(Instant now) {
        sessions.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
    }

    private void evictOldestIfAtCapacity() {
        int max = properties.getMaxSessions();
        while (sessions.size() >= max) {
            Optional<Map.Entry<String, AdminSession>> oldest = sessions.entrySet().stream()
                    .min(Comparator.comparing(e -> e.getValue().createdAt()));
            if (oldest.isEmpty()) {
                break;
            }
            sessions.remove(oldest.get().getKey(), oldest.get().getValue());
        }
    }

    private byte[] randomBytes(int length) {
        byte[] buf = new byte[length];
        secureRandom.nextBytes(buf);
        return buf;
    }

    private String randomUrlToken(int numBytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(numBytes));
    }

    private static byte[] deriveKey(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance(SecurityConstants.PBKDF2_ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.AUTH_PBKDF2_UNAVAILABLE, ex);
        } finally {
            spec.clearPassword();
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    public record AdminSession(
            String id,
            String username,
            String csrfToken,
            Instant createdAt,
            Instant absoluteExpiresAt,
            AtomicReference<Instant> idleExpiresAt,
            boolean rememberMe
    ) {
        public AdminSession(
                String id,
                String username,
                String csrfToken,
                Instant createdAt,
                Instant absoluteExpiresAt,
                AtomicReference<Instant> idleExpiresAt
        ) {
            this(id, username, csrfToken, createdAt, absoluteExpiresAt, idleExpiresAt, false);
        }

        public boolean isExpired(Instant now) {
            return !now.isBefore(absoluteExpiresAt) || !now.isBefore(idleExpiresAt.get());
        }

        public void touch(Instant now, Duration ttl) {
            Instant candidate = now.plus(ttl);
            Instant bounded = candidate.isAfter(absoluteExpiresAt) ? absoluteExpiresAt : candidate;
            idleExpiresAt.set(bounded);
        }
    }

    public record AuthResult(Status status, AdminSession session, long retryAfterSeconds) {
        public enum Status {
            SUCCESS,
            INVALID_CREDENTIALS,
            LOCKED_OUT
        }

        public static AuthResult success(AdminSession session) {
            return new AuthResult(Status.SUCCESS, session, 0);
        }

        public static AuthResult invalid() {
            return new AuthResult(Status.INVALID_CREDENTIALS, null, 0);
        }

        public static AuthResult locked(long retryAfterSeconds) {
            return new AuthResult(Status.LOCKED_OUT, null, retryAfterSeconds);
        }
    }
}
