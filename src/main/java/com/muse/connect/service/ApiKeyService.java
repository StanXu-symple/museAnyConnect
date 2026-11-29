package com.muse.connect.service;

import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.model.ApiKeyRecord;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.repository.ApiKeyRepository;
import com.muse.connect.security.ApiRoutePolicy.RouteRequirement;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.security.CidrMatcher;
import com.muse.connect.security.IpFailureLockoutGuard;
import com.muse.connect.security.IpFailureLockoutGuard.LockoutOutcome;
import com.muse.connect.security.TokenBucketRateLimiter;
import com.muse.connect.security.TokenBucketRateLimiter.RateLimitDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 托管 API 密钥全生命周期管理与请求鉴权风控核心服务。
 * <p>
 * 核心职责：
 * 1) 签发高熵随机密钥（格式 {@code mk_<id>_<secret>}），仅在 SQLite 持久化随机盐与 SHA-256 摘要，绝不落盘明文；
 * 2) 热路径通过内存缓存 O(1) 校验密钥、过期时间、吊销状态、最小权限（Scope + Profile 绑定）与单密钥/全局 IP 白名单；
 * 3) 内置按 IP 防爆破锁定与双层有界内存令牌桶限流（按密钥 + 按 IP），最近使用时间仅驻留内存，零 SQLite 写放大；
 * 4) 支持平滑密钥轮换（签发新密钥并为旧密钥自动设置宽限期过期时间）。
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    private static final int KEY_ID_LENGTH = 12;
    private static final int SECRET_BYTES = 32;
    private static final int SALT_BYTES = 16;
    private static final int MAX_NAME_LENGTH = 64;
    private static final long MILLIS_PER_HOUR = Duration.ofHours(1).toMillis();
    private static final long MILLIS_PER_DAY = Duration.ofDays(1).toMillis();

    private final SecureRandom secureRandom = new SecureRandom();
    private final ApiKeyRepository repository;
    private final ApiSecurityProperties securityProperties;

    private final CidrMatcher globalAllowedCidrs;
    private final IpFailureLockoutGuard failureGuard;
    private final TokenBucketRateLimiter rateLimiter = new TokenBucketRateLimiter();

    private final boolean bootstrapKeyEnabled;
    private final byte[] bootstrapSalt;
    private final byte[] bootstrapHash;

    /** 活跃与历史托管密钥内存索引（keyId -> CachedKey），所有增删改操作同步刷新 */
    private final ConcurrentHashMap<String, CachedKey> keyCache = new ConcurrentHashMap<>();
    /** 仅驻留 JVM 内存的最近使用时间记录（不写库） */
    private final ConcurrentHashMap<String, Long> lastUsedAtById = new ConcurrentHashMap<>();

    public ApiKeyService(
            ApiKeyRepository repository,
            ApiSecurityProperties securityProperties,
            BootstrapCredentialsManager credentialsManager
    ) {
        this.repository = repository;
        this.securityProperties = securityProperties;
        this.globalAllowedCidrs = CidrMatcher.parse(securityProperties.getAllowedCidrs());
        this.failureGuard = new IpFailureLockoutGuard(
                securityProperties.getMaxFailedAttempts(),
                Duration.ofMinutes(securityProperties.getLockoutMinutes())
        );

        String initBootstrapKey = credentialsManager.consumeBootstrapApiKey();
        if (StringUtils.hasText(initBootstrapKey)) {
            this.bootstrapSalt = randomBytes(SALT_BYTES);
            this.bootstrapHash = sha256Salted(this.bootstrapSalt, initBootstrapKey.trim());
            this.bootstrapKeyEnabled = true;
            log.info(LogMessageConstants.API_BOOTSTRAP_KEY_INFO, credentialsManager.getCredentialsFilePath());
        } else {
            this.bootstrapSalt = null;
            this.bootstrapHash = null;
            this.bootstrapKeyEnabled = false;
        }

        reloadCache();
        if (!this.bootstrapKeyEnabled) {
            log.info(
                    LogMessageConstants.API_BOOTSTRAP_KEY_DISABLED_INFO,
                    credentialsManager.getCredentialsFilePath(),
                    countActiveKeys()
            );
        }
    }

    /** 重新从 SQLite 加载全部托管密钥到内存索引 */
    public final void reloadCache() {
        keyCache.clear();
        for (ApiKeyRecord record : repository.findAll()) {
            keyCache.put(record.getId(), toCachedKey(record));
        }
    }

    public boolean isBootstrapKeyEnabled() {
        return bootstrapKeyEnabled;
    }

    /** 是否存在任意可用的机器 API 密钥（环境变量引导密钥或活跃托管密钥） */
    public boolean hasAnyActiveKey() {
        return bootstrapKeyEnabled || countActiveKeys() > 0;
    }

    public long countActiveKeys() {
        long now = System.currentTimeMillis();
        return keyCache.values().stream()
                .filter(c -> c.record().isActive(now))
                .count();
    }

    public List<ApiKeyRecord> listKeys() {
        return keyCache.values().stream()
                .map(c -> c.record().viewCopy(lastUsedAtById.get(c.record().getId())))
                .sorted(Comparator.comparingLong(ApiKeyRecord::getCreatedAt).reversed())
                .toList();
    }

    /** 签发一把新的托管 API 密钥，返回值包含仅此一次可见的明文密钥 */
    public IssuedApiKey createKey(CreateApiKeyRequest request) {
        String name = normalizeAndValidateName(request.name());
        Set<ApiKeyScope> scopes = normalizeAndValidateScopes(request.scopes());
        Set<String> profileIds = normalizeProfileIds(request.allowedProfileIds());
        String normalizedCidrs = CidrMatcher.normalizeAndValidate(request.allowedCidrs());
        int rateLimitRpm = normalizeRateLimitRpm(request.rateLimitRpm());
        Long expiresAt = resolveExpiresAt(request.ttlDays());

        return persistNewKey(name, scopes, profileIds, normalizedCidrs, rateLimitRpm, expiresAt, null, request.ttlDays());
    }

    /**
     * 平滑轮换指定 API 密钥：
     * 1) 继承原密钥的名称、Scope、允许连接器列表、IP 白名单与限流配置签发一把新密钥；
     * 2) 根据宽限期配置，若 graceHours > 0 则将旧密钥过期时间收紧至 {@code now + graceHours}（不延长原本更早的过期时间），
     *    若 graceHours == 0 则立即吊销旧密钥。
     */
    public RotatedApiKey rotateKey(String id, Integer customGraceHours) {
        CachedKey existing = keyCache.get(id);
        if (existing == null) {
            throw new ConnectorException(HttpStatus.NOT_FOUND, ExceptionMessageConstants.API_KEY_NOT_FOUND_PREFIX + id);
        }
        ApiKeyRecord oldRecord = existing.record();
        if (oldRecord.isRevoked()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.API_KEY_CANNOT_ROTATE_REVOKED);
        }

        int graceHours = customGraceHours != null
                ? Math.max(0, Math.min(720, customGraceHours))
                : securityProperties.getRotationGraceHours();
        int defaultTtlDays = securityProperties.getDefaultKeyTtlDays();
        Long newExpiresAt = oldRecord.getExpiresAt() == null
                ? null
                : resolveExpiresAt(defaultTtlDays > 0 ? defaultTtlDays : 90);

        IssuedApiKey issued = persistNewKey(
                oldRecord.getName(),
                oldRecord.getScopes(),
                oldRecord.getAllowedProfileIds(),
                oldRecord.getAllowedCidrs(),
                oldRecord.getRateLimitRpm(),
                newExpiresAt,
                oldRecord.getId(),
                defaultTtlDays
        );

        long now = System.currentTimeMillis();
        Long updatedOldExpiresAt = oldRecord.getExpiresAt();
        Long updatedOldRevokedAt = oldRecord.getRevokedAt();
        if (graceHours == 0) {
            updatedOldRevokedAt = now;
        } else {
            long graceDeadline = now + graceHours * MILLIS_PER_HOUR;
            updatedOldExpiresAt = (updatedOldExpiresAt == null)
                    ? graceDeadline
                    : Math.min(updatedOldExpiresAt, graceDeadline);
        }

        repository.updateLifecycle(oldRecord.getId(), updatedOldExpiresAt, updatedOldRevokedAt, now);
        oldRecord.setExpiresAt(updatedOldExpiresAt);
        oldRecord.setRevokedAt(updatedOldRevokedAt);
        oldRecord.setUpdatedAt(now);
        keyCache.put(oldRecord.getId(), toCachedKey(oldRecord));

        log.info(LogMessageConstants.API_KEY_ROTATED_INFO, oldRecord.getName(), issued.record().getKeyPrefix(), graceHours);
        return new RotatedApiKey(issued.record(), issued.plainKey(), graceHours);
    }

    /** 立即吊销指定 API 密钥 */
    public ApiKeyRecord revokeKey(String id) {
        CachedKey existing = keyCache.get(id);
        if (existing == null) {
            throw new ConnectorException(HttpStatus.NOT_FOUND, ExceptionMessageConstants.API_KEY_NOT_FOUND_PREFIX + id);
        }
        ApiKeyRecord record = existing.record();
        long now = System.currentTimeMillis();
        if (!record.isRevoked()) {
            repository.updateLifecycle(id, record.getExpiresAt(), now, now);
            record.setRevokedAt(now);
            record.setUpdatedAt(now);
            keyCache.put(id, toCachedKey(record));
            log.info(LogMessageConstants.API_KEY_REVOKED_INFO, record.getName(), id);
        }
        return record.viewCopy(lastUsedAtById.get(id));
    }

    /** 永久删除指定 API 密钥 */
    public void deleteKey(String id) {
        if (!repository.deleteById(id)) {
            throw new ConnectorException(HttpStatus.NOT_FOUND, ExceptionMessageConstants.API_KEY_NOT_FOUND_PREFIX + id);
        }
        keyCache.remove(id);
        lastUsedAtById.remove(id);
    }

    /**
     * 对携带 {@code X-Muse-Key} 的 API 请求执行完整鉴权、最小权限校验、IP 白名单、防爆破锁定与速率限制。
     */
    public ApiAuthDecision authenticateAndAuthorize(String rawKey, String clientIp, RouteRequirement routeReq) {
        // 1. 检查来源 IP 是否处于防爆破锁定状态
        long lockedSeconds = failureGuard.getLockoutRemainingSeconds(clientIp);
        if (lockedSeconds > 0) {
            return ApiAuthDecision.lockedOut(lockedSeconds);
        }

        // 2. 检查全局 API IP 白名单
        if (!globalAllowedCidrs.isEmpty() && !globalAllowedCidrs.matches(clientIp)) {
            return ApiAuthDecision.forbidden(ExceptionMessageConstants.AUTH_API_IP_NOT_ALLOWED);
        }

        // 3. 校验密钥凭据（托管密钥或显式环境变量引导密钥）
        String trimmedKey = rawKey == null ? RouteConstants.EMPTY : rawKey.trim();
        KeyVerification verification = verifyCredential(trimmedKey);
        if (verification.status() != VerifyStatus.VALID) {
            LockoutOutcome outcome = failureGuard.recordFailure(clientIp);
            if (outcome.locked()) {
                log.warn(LogMessageConstants.API_AUTH_IP_LOCKED_WARN, clientIp, outcome.attempts());
                return ApiAuthDecision.lockedOut(outcome.retryAfterSeconds());
            }
            return switch (verification.status()) {
                case EXPIRED -> ApiAuthDecision.unauthorized(ExceptionMessageConstants.AUTH_API_KEY_EXPIRED);
                case REVOKED -> ApiAuthDecision.unauthorized(ExceptionMessageConstants.AUTH_API_KEY_REVOKED);
                default -> ApiAuthDecision.unauthorized(ExceptionMessageConstants.AUTH_INVALID_API_KEY);
            };
        }

        // 密钥有效，清除该 IP 的失败计数
        failureGuard.reset(clientIp);
        AuthenticatedPrincipal principal = verification.principal();

        // 4. 校验单密钥级 IP 白名单
        if (!verification.keyCidrMatcher().isEmpty() && !verification.keyCidrMatcher().matches(clientIp)) {
            return ApiAuthDecision.forbidden(ExceptionMessageConstants.AUTH_API_IP_NOT_ALLOWED);
        }

        // 5. 校验路由平面（管理面禁止 API Key 访问）与 Scope / Profile 最小权限
        if (routeReq.adminOnly()) {
            return ApiAuthDecision.forbidden(ExceptionMessageConstants.AUTH_ADMIN_SESSION_REQUIRED);
        }
        if (routeReq.requiredScope() != null && !principal.scopes().contains(routeReq.requiredScope())) {
            return ApiAuthDecision.forbidden(
                    ExceptionMessageConstants.AUTH_API_KEY_SCOPE_FORBIDDEN_FMT.formatted(routeReq.requiredScope().getCode())
            );
        }
        if (StringUtils.hasText(routeReq.targetProfileId())
                && !principal.allowedProfileIds().isEmpty()
                && !principal.allowedProfileIds().contains(routeReq.targetProfileId())) {
            return ApiAuthDecision.forbidden(
                    ExceptionMessageConstants.AUTH_API_KEY_PROFILE_FORBIDDEN_FMT.formatted(routeReq.targetProfileId())
            );
        }

        // 6. 双层速率限制：按密钥配额 + 按来源 IP 配额
        int keyRpm = principal.rateLimitRpm() > 0 ? principal.rateLimitRpm() : securityProperties.getRateLimitRpm();
        int keyBurst = Math.min(keyRpm, securityProperties.getRateLimitBurst());
        RateLimitDecision keyDecision = rateLimiter.tryConsume(
                SecurityConstants.RATE_BUCKET_KEY_PREFIX + principal.id(),
                keyRpm,
                keyBurst
        );
        if (!keyDecision.allowed()) {
            return ApiAuthDecision.rateLimited(keyDecision);
        }

        int ipRpm = Math.max(keyRpm, securityProperties.getRateLimitRpm());
        int ipBurst = Math.min(ipRpm, securityProperties.getRateLimitBurst());
        RateLimitDecision ipDecision = rateLimiter.tryConsume(
                SecurityConstants.RATE_BUCKET_IP_PREFIX + clientIp,
                ipRpm,
                ipBurst
        );
        if (!ipDecision.allowed()) {
            return ApiAuthDecision.rateLimited(ipDecision);
        }

        // 7. 仅在 JVM 内存更新最近使用时间，不触发 SQLite 写入
        lastUsedAtById.put(principal.id(), System.currentTimeMillis());
        int effectiveRemaining = Math.min(keyDecision.remaining(), ipDecision.remaining());
        RateLimitDecision merged = new RateLimitDecision(true, keyDecision.limitRpm(), effectiveRemaining, 0L);
        return ApiAuthDecision.allowed(principal, merged);
    }

    /** 校验密钥密文并检查生命周期状态（先做常量时间密文校验，再判定吊销/过期，防止枚举密钥 ID） */
    private KeyVerification verifyCredential(String trimmedKey) {
        if (!StringUtils.hasText(trimmedKey)) {
            return KeyVerification.invalid();
        }

        // 1. 优先按托管密钥格式 mk_<id>_<secret> O(1) 定位
        if (trimmedKey.startsWith(SecurityConstants.API_KEY_PREFIX)) {
            String withoutPrefix = trimmedKey.substring(SecurityConstants.API_KEY_PREFIX.length());
            int sepIdx = withoutPrefix.indexOf(SecurityConstants.API_KEY_DELIMITER);
            if (sepIdx > 0 && sepIdx < withoutPrefix.length() - 1) {
                String keyId = withoutPrefix.substring(0, sepIdx);
                String secret = withoutPrefix.substring(sepIdx + 1);
                CachedKey cached = keyCache.get(keyId);
                if (cached != null) {
                    byte[] computed = sha256Salted(cached.salt(), secret);
                    if (MessageDigest.isEqual(cached.secretHash(), computed)) {
                        ApiKeyRecord record = cached.record();
                        if (record.isRevoked()) {
                            return KeyVerification.revoked();
                        }
                        if (record.isExpired(System.currentTimeMillis())) {
                            return KeyVerification.expired();
                        }
                        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                                record.getId(),
                                record.getName(),
                                record.getKeyPrefix(),
                                Set.copyOf(record.getScopes()),
                                Set.copyOf(record.getAllowedProfileIds()),
                                record.getRateLimitRpm(),
                                false
                        );
                        return KeyVerification.valid(principal, cached.cidrMatcher());
                    }
                    return KeyVerification.invalid();
                }
            }
        }

        // 2. 兼容显式配置的环境变量引导密钥（仅授予数据面权限，禁止访问管理面）
        if (bootstrapKeyEnabled) {
            byte[] computed = sha256Salted(bootstrapSalt, trimmedKey);
            if (MessageDigest.isEqual(bootstrapHash, computed)) {
                AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                        SecurityConstants.BOOTSTRAP_KEY_ID,
                        SecurityConstants.BOOTSTRAP_KEY_NAME,
                        SecurityConstants.BOOTSTRAP_KEY_ID,
                        Set.copyOf(ApiKeyScope.allDataPlaneScopes()),
                        Set.of(),
                        0,
                        true
                );
                return KeyVerification.valid(principal, CidrMatcher.parse(RouteConstants.EMPTY));
            }
        }

        return KeyVerification.invalid();
    }

    private IssuedApiKey persistNewKey(
            String name,
            Set<ApiKeyScope> scopes,
            Set<String> profileIds,
            String normalizedCidrs,
            int rateLimitRpm,
            Long expiresAt,
            String rotatedFromId,
            Integer logTtlDays
    ) {
        String keyId = generateUniqueKeyId();
        String secret = randomUrlToken(SECRET_BYTES);
        String keyPrefix = SecurityConstants.API_KEY_PREFIX + keyId;
        String plainKey = keyPrefix + SecurityConstants.API_KEY_DELIMITER + secret;

        byte[] salt = randomBytes(SALT_BYTES);
        byte[] hash = sha256Salted(salt, secret);
        long now = System.currentTimeMillis();

        ApiKeyRecord record = new ApiKeyRecord();
        record.setId(keyId);
        record.setName(name);
        record.setKeyPrefix(keyPrefix);
        record.setSaltB64(Base64.getEncoder().encodeToString(salt));
        record.setSecretHashB64(Base64.getEncoder().encodeToString(hash));
        record.setScopes(scopes);
        record.setAllowedProfileIds(profileIds);
        record.setAllowedCidrs(normalizedCidrs);
        record.setRateLimitRpm(rateLimitRpm);
        record.setExpiresAt(expiresAt);
        record.setRevokedAt(null);
        record.setRotatedFromId(rotatedFromId);
        record.setCreatedAt(now);
        record.setUpdatedAt(now);

        repository.insert(record);
        keyCache.put(keyId, toCachedKey(record));

        log.info(
                LogMessageConstants.API_KEY_CREATED_INFO,
                name,
                keyPrefix,
                ApiKeyScope.toCsv(scopes),
                profileIds.isEmpty() ? SecurityConstants.WILDCARD_ALL : ApiKeyRecord.toIdCsv(profileIds),
                logTtlDays != null ? logTtlDays : 0
        );
        return new IssuedApiKey(record.viewCopy(null), plainKey);
    }

    private CachedKey toCachedKey(ApiKeyRecord record) {
        byte[] salt = Base64.getDecoder().decode(record.getSaltB64());
        byte[] hash = Base64.getDecoder().decode(record.getSecretHashB64());
        CidrMatcher matcher = CidrMatcher.parse(record.getAllowedCidrs());
        return new CachedKey(record, salt, hash, matcher);
    }

    private String normalizeAndValidateName(String rawName) {
        if (!StringUtils.hasText(rawName)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.API_KEY_NAME_REQUIRED);
        }
        String trimmed = rawName.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.API_KEY_NAME_TOO_LONG);
        }
        return trimmed;
    }

    private Set<ApiKeyScope> normalizeAndValidateScopes(Collection<String> rawScopes) {
        Set<ApiKeyScope> scopes = new LinkedHashSet<>();
        if (rawScopes != null) {
            for (String item : rawScopes) {
                ApiKeyScope.fromCode(item).ifPresent(scopes::add);
            }
        }
        if (scopes.isEmpty()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.API_KEY_SCOPE_REQUIRED);
        }
        return scopes;
    }

    private Set<String> normalizeProfileIds(Collection<String> rawProfiles) {
        Set<String> result = new LinkedHashSet<>();
        if (rawProfiles == null) {
            return result;
        }
        for (String item : rawProfiles) {
            if (!StringUtils.hasText(item)) {
                continue;
            }
            for (String token : item.split(SecurityConstants.LIST_SPLIT_REGEX)) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    private int normalizeRateLimitRpm(Integer rpm) {
        if (rpm == null || rpm <= 0) {
            return 0;
        }
        return Math.min(100_000, rpm);
    }

    private Long resolveExpiresAt(Integer ttlDays) {
        int effectiveDays = ttlDays != null ? ttlDays : securityProperties.getDefaultKeyTtlDays();
        if (effectiveDays <= 0) {
            return null;
        }
        int bounded = Math.min(3650, effectiveDays);
        return System.currentTimeMillis() + bounded * MILLIS_PER_DAY;
    }

    private String generateUniqueKeyId() {
        String alphabet = SecurityConstants.API_KEY_ID_ALPHABET;
        for (int attempt = 0; attempt < 16; attempt++) {
            StringBuilder sb = new StringBuilder(KEY_ID_LENGTH);
            for (int i = 0; i < KEY_ID_LENGTH; i++) {
                sb.append(alphabet.charAt(secureRandom.nextInt(alphabet.length())));
            }
            String candidate = sb.toString();
            if (!keyCache.containsKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException(ExceptionMessageConstants.API_KEY_ID_ALLOCATION_FAILED);
    }

    private byte[] randomBytes(int length) {
        byte[] buf = new byte[length];
        secureRandom.nextBytes(buf);
        return buf;
    }

    private String randomUrlToken(int numBytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(numBytes));
    }

    private static byte[] sha256Salted(byte[] salt, String secret) {
        try {
            MessageDigest md = MessageDigest.getInstance(SecurityConstants.HASH_ALGORITHM_SHA256);
            md.update(salt);
            md.update(secret.getBytes(StandardCharsets.UTF_8));
            return md.digest();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.SHA256_UNAVAILABLE, ex);
        }
    }

    private record CachedKey(ApiKeyRecord record, byte[] salt, byte[] secretHash, CidrMatcher cidrMatcher) {}

    private enum VerifyStatus {
        VALID,
        INVALID,
        EXPIRED,
        REVOKED
    }

    private record KeyVerification(VerifyStatus status, AuthenticatedPrincipal principal, CidrMatcher keyCidrMatcher) {
        static KeyVerification valid(AuthenticatedPrincipal principal, CidrMatcher matcher) {
            return new KeyVerification(VerifyStatus.VALID, principal, matcher);
        }

        static KeyVerification invalid() {
            return new KeyVerification(VerifyStatus.INVALID, null, null);
        }

        static KeyVerification expired() {
            return new KeyVerification(VerifyStatus.EXPIRED, null, null);
        }

        static KeyVerification revoked() {
            return new KeyVerification(VerifyStatus.REVOKED, null, null);
        }
    }

    /** 新建 API 密钥请求参数 */
    public record CreateApiKeyRequest(
            String name,
            Collection<String> scopes,
            Collection<String> allowedProfileIds,
            String allowedCidrs,
            Integer rateLimitRpm,
            Integer ttlDays
    ) {}

    /** 新签发的 API 密钥（plainKey 仅此一次返回，不落库） */
    public record IssuedApiKey(ApiKeyRecord record, String plainKey) {}

    /** 轮换后的 API 密钥结果 */
    public record RotatedApiKey(ApiKeyRecord newRecord, String plainKey, int graceHours) {}

    /** 已通过认证的 API 密钥主体信息 */
    public record AuthenticatedPrincipal(
            String id,
            String name,
            String keyPrefix,
            Set<ApiKeyScope> scopes,
            Set<String> allowedProfileIds,
            int rateLimitRpm,
            boolean bootstrapEnvKey
    ) {}

    /** API 请求鉴权与风控最终判决结果 */
    public record ApiAuthDecision(
            boolean allowed,
            int httpStatus,
            String errorMessage,
            AuthenticatedPrincipal principal,
            RateLimitDecision rateLimit,
            long retryAfterSeconds
    ) {
        public static ApiAuthDecision allowed(AuthenticatedPrincipal principal, RateLimitDecision rateLimit) {
            return new ApiAuthDecision(true, HttpStatus.OK.value(), null, principal, rateLimit, 0L);
        }

        public static ApiAuthDecision unauthorized(String message) {
            return new ApiAuthDecision(false, HttpStatus.UNAUTHORIZED.value(), message, null, null, 0L);
        }

        public static ApiAuthDecision forbidden(String message) {
            return new ApiAuthDecision(false, HttpStatus.FORBIDDEN.value(), message, null, null, 0L);
        }

        public static ApiAuthDecision lockedOut(long retryAfterSeconds) {
            return new ApiAuthDecision(
                    false,
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    ExceptionMessageConstants.AUTH_API_IP_LOCKED_FMT.formatted(retryAfterSeconds),
                    null,
                    null,
                    retryAfterSeconds
            );
        }

        public static ApiAuthDecision rateLimited(RateLimitDecision decision) {
            return new ApiAuthDecision(
                    false,
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    ExceptionMessageConstants.AUTH_API_RATE_LIMITED_FMT.formatted(decision.retryAfterSeconds()),
                    null,
                    decision,
                    decision.retryAfterSeconds()
            );
        }
    }
}
