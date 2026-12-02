package com.muse.connect.config;

import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.StorageConstants;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * API 安全纵深防护配置属性（速率限制、防爆破锁定、IP 白名单、可信代理与密钥生命周期默认值）。
 */
@ConfigurationProperties(prefix = StorageConstants.PREFIX_MUSE_SECURITY)
public class ApiSecurityProperties {

    /** 全局 API 允许来源 IP/CIDR 白名单（逗号或换行分隔，留空表示不限） */
    private String allowedCidrs = RouteConstants.EMPTY;
    /** 受信任反向代理 IP/CIDR 列表（仅当直连对端命中时才采信 X-Forwarded-For / X-Forwarded-Proto） */
    private String trustedProxies = RouteConstants.EMPTY;
    /** 默认每分钟允许最大请求数（RPM） */
    private int rateLimitRpm = 120;
    /** 默认令牌桶突发容量 */
    private int rateLimitBurst = 30;
    /** 单个 IP 连续提交无效 API Key 触发锁定的失败次数阈值 */
    private int maxFailedAttempts = 10;
    /** API 防爆破锁定冷却时间（分钟） */
    private int lockoutMinutes = 15;
    /** 新建 API Key 的默认有效期（天，0 表示不过期） */
    private int defaultKeyTtlDays = 90;
    /** 轮换 API Key 时旧密钥自动保留的宽限期（小时，0 表示立即吊销旧密钥） */
    private int rotationGraceHours = 24;
    /** 是否在 CSP 中放行 Cloudflare 代理自动注入的 Web Analytics 脚本（默认开启以兼容 Cloudflare 域名接入） */
    private boolean allowCloudflareInsights = true;

    public String getAllowedCidrs() {
        return allowedCidrs;
    }

    public void setAllowedCidrs(String allowedCidrs) {
        this.allowedCidrs = allowedCidrs == null ? RouteConstants.EMPTY : allowedCidrs.trim();
    }

    public String getTrustedProxies() {
        return trustedProxies;
    }

    public void setTrustedProxies(String trustedProxies) {
        this.trustedProxies = trustedProxies == null ? RouteConstants.EMPTY : trustedProxies.trim();
    }

    public int getRateLimitRpm() {
        return rateLimitRpm;
    }

    public void setRateLimitRpm(int rateLimitRpm) {
        this.rateLimitRpm = clamp(rateLimitRpm, 1, 100_000, 120);
    }

    public int getRateLimitBurst() {
        return rateLimitBurst;
    }

    public void setRateLimitBurst(int rateLimitBurst) {
        this.rateLimitBurst = clamp(rateLimitBurst, 1, 10_000, 30);
    }

    public int getMaxFailedAttempts() {
        return maxFailedAttempts;
    }

    public void setMaxFailedAttempts(int maxFailedAttempts) {
        this.maxFailedAttempts = clamp(maxFailedAttempts, 1, 200, 10);
    }

    public int getLockoutMinutes() {
        return lockoutMinutes;
    }

    public void setLockoutMinutes(int lockoutMinutes) {
        this.lockoutMinutes = clamp(lockoutMinutes, 1, 1440, 15);
    }

    public int getDefaultKeyTtlDays() {
        return defaultKeyTtlDays;
    }

    public void setDefaultKeyTtlDays(int defaultKeyTtlDays) {
        if (defaultKeyTtlDays < 0) {
            this.defaultKeyTtlDays = 90;
            return;
        }
        this.defaultKeyTtlDays = Math.min(3650, defaultKeyTtlDays);
    }

    public int getRotationGraceHours() {
        return rotationGraceHours;
    }

    public void setRotationGraceHours(int rotationGraceHours) {
        if (rotationGraceHours < 0) {
            this.rotationGraceHours = 24;
            return;
        }
        this.rotationGraceHours = Math.min(720, rotationGraceHours);
    }

    public boolean isAllowCloudflareInsights() {
        return allowCloudflareInsights;
    }

    public void setAllowCloudflareInsights(boolean allowCloudflareInsights) {
        this.allowCloudflareInsights = allowCloudflareInsights;
    }

    private int clamp(int value, int min, int max, int fallback) {
        if (value <= 0) {
            return fallback;
        }
        return Math.min(max, Math.max(min, value));
    }
}
