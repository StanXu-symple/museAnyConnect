package com.muse.connect.model;

import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.WebViewConstants;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 托管 API 密钥配置模型（仅包含脱敏前缀、随机盐与摘要及策略元数据，绝不保存明文密钥）。
 */
public class ApiKeyRecord {

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern(WebViewConstants.TIME_PATTERN_YMD_HM).withZone(ZoneId.systemDefault());

    private String id;
    private String name;
    private String keyPrefix;
    private String saltB64;
    private String secretHashB64;
    private Set<ApiKeyScope> scopes = new LinkedHashSet<>();
    private Set<String> allowedProfileIds = new LinkedHashSet<>();
    private String allowedCidrs = "";
    private int rateLimitRpm;
    private Long expiresAt;
    private Long revokedAt;
    private String rotatedFromId;
    private long createdAt;
    private long updatedAt;

    /** 仅驻留 JVM 内存的最近使用时间戳（不写入 SQLite） */
    private Long lastUsedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String getSaltB64() {
        return saltB64;
    }

    public void setSaltB64(String saltB64) {
        this.saltB64 = saltB64;
    }

    public String getSecretHashB64() {
        return secretHashB64;
    }

    public void setSecretHashB64(String secretHashB64) {
        this.secretHashB64 = secretHashB64;
    }

    public Set<ApiKeyScope> getScopes() {
        return scopes;
    }

    public void setScopes(Set<ApiKeyScope> scopes) {
        this.scopes = scopes == null ? new LinkedHashSet<>() : new LinkedHashSet<>(scopes);
    }

    public Set<String> getAllowedProfileIds() {
        return allowedProfileIds;
    }

    public void setAllowedProfileIds(Set<String> allowedProfileIds) {
        this.allowedProfileIds = allowedProfileIds == null ? new LinkedHashSet<>() : new LinkedHashSet<>(allowedProfileIds);
    }

    public String getAllowedCidrs() {
        return allowedCidrs;
    }

    public void setAllowedCidrs(String allowedCidrs) {
        this.allowedCidrs = allowedCidrs == null ? "" : allowedCidrs;
    }

    public int getRateLimitRpm() {
        return rateLimitRpm;
    }

    public void setRateLimitRpm(int rateLimitRpm) {
        this.rateLimitRpm = rateLimitRpm;
    }

    public Long getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Long expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Long getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(Long revokedAt) {
        this.revokedAt = revokedAt;
    }

    public String getRotatedFromId() {
        return rotatedFromId;
    }

    public void setRotatedFromId(String rotatedFromId) {
        this.rotatedFromId = rotatedFromId;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(long updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Long getLastUsedAt() {
        return lastUsedAt;
    }

    public void setLastUsedAt(Long lastUsedAt) {
        this.lastUsedAt = lastUsedAt;
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public boolean isExpired(long nowEpochMillis) {
        return expiresAt != null && nowEpochMillis >= expiresAt;
    }

    public boolean isExpiredNow() {
        return isExpired(System.currentTimeMillis());
    }

    public boolean isActive(long nowEpochMillis) {
        return !isRevoked() && !isExpired(nowEpochMillis);
    }

    public boolean isActiveNow() {
        return isActive(System.currentTimeMillis());
    }

    public String formattedCreatedAt() {
        return TIME_FORMATTER.format(Instant.ofEpochMilli(createdAt));
    }

    public String formattedExpiresAt() {
        if (expiresAt == null) {
            return WebViewConstants.LABEL_NEVER_EXPIRES;
        }
        return TIME_FORMATTER.format(Instant.ofEpochMilli(expiresAt));
    }

    public String formattedLastUsedAt() {
        if (lastUsedAt == null) {
            return WebViewConstants.LABEL_NEVER_USED;
        }
        return TIME_FORMATTER.format(Instant.ofEpochMilli(lastUsedAt));
    }

    public String allowedProfilesSummary() {
        if (allowedProfileIds == null || allowedProfileIds.isEmpty()) {
            return WebViewConstants.LABEL_ALL_PROFILES;
        }
        return String.join(SecurityConstants.LIST_JOIN_DELIMITER + " ", allowedProfileIds);
    }

    public String allowedCidrsSummary() {
        if (allowedCidrs == null || allowedCidrs.isBlank()) {
            return WebViewConstants.LABEL_ANY_IP;
        }
        return allowedCidrs;
    }

    /** 构造不包含盐值和哈希的浅拷贝，用于视图展示 */
    public ApiKeyRecord viewCopy(Long inMemoryLastUsedAt) {
        ApiKeyRecord copy = new ApiKeyRecord();
        copy.setId(this.id);
        copy.setName(this.name);
        copy.setKeyPrefix(this.keyPrefix);
        copy.setScopes(this.scopes);
        copy.setAllowedProfileIds(this.allowedProfileIds);
        copy.setAllowedCidrs(this.allowedCidrs);
        copy.setRateLimitRpm(this.rateLimitRpm);
        copy.setExpiresAt(this.expiresAt);
        copy.setRevokedAt(this.revokedAt);
        copy.setRotatedFromId(this.rotatedFromId);
        copy.setCreatedAt(this.createdAt);
        copy.setUpdatedAt(this.updatedAt);
        copy.setLastUsedAt(inMemoryLastUsedAt);
        return copy;
    }

    public static Set<String> parseIdCsv(String csv) {
        Set<String> result = new LinkedHashSet<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String token : csv.split(SecurityConstants.LIST_SPLIT_REGEX)) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    public static String toIdCsv(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        return ids.stream()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(SecurityConstants.LIST_JOIN_DELIMITER));
    }
}
