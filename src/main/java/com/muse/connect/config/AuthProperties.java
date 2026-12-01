package com.muse.connect.config;

import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.StorageConstants;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 管理员登录会话与防爆破配置属性。
 * 密码不再通过硬编码默认值或环境变量注入，而是由 {@code BootstrapCredentialsManager} 自动生成并持久化在数据卷初始化目录。
 */
@ConfigurationProperties(prefix = StorageConstants.PREFIX_MUSE_AUTH)
public class AuthProperties {

    private String username = SecurityConstants.DEFAULT_ADMIN_USERNAME;
    private int sessionTtlMinutes = 720;
    /** 勾选“保持登录状态”时的长效 HttpOnly 会话有效期天数（默认 7 天） */
    private int rememberMeDays = 7;
    private int maxFailedAttempts = 5;
    private int lockoutMinutes = 15;
    private int maxSessions = 64;
    /** 默认禁止明文导出连接器凭据，需显式开启 MUSE_ALLOW_RAW_EXPORT=true */
    private boolean allowRawExport = false;
    /** 是否强制对会话 Cookie 启用 Secure 属性并下发 HSTS（生产纯 HTTPS 部署建议开启 MUSE_AUTH_FORCE_SECURE_COOKIE=true） */
    private boolean forceSecureCookie = false;

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username == null ? RouteConstants.EMPTY : username.trim();
    }

    public int getSessionTtlMinutes() {
        return sessionTtlMinutes;
    }

    public void setSessionTtlMinutes(int sessionTtlMinutes) {
        this.sessionTtlMinutes = clamp(sessionTtlMinutes, 5, 43200, 720);
    }

    public int getRememberMeDays() {
        return rememberMeDays;
    }

    public void setRememberMeDays(int rememberMeDays) {
        this.rememberMeDays = clamp(rememberMeDays, 1, 30, 7);
    }

    public int getMaxFailedAttempts() {
        return maxFailedAttempts;
    }

    public void setMaxFailedAttempts(int maxFailedAttempts) {
        this.maxFailedAttempts = clamp(maxFailedAttempts, 1, 100, 5);
    }

    public int getLockoutMinutes() {
        return lockoutMinutes;
    }

    public void setLockoutMinutes(int lockoutMinutes) {
        this.lockoutMinutes = clamp(lockoutMinutes, 1, 1440, 15);
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = clamp(maxSessions, 1, 512, 64);
    }

    public boolean isAllowRawExport() {
        return allowRawExport;
    }

    public void setAllowRawExport(boolean allowRawExport) {
        this.allowRawExport = allowRawExport;
    }

    public boolean isForceSecureCookie() {
        return forceSecureCookie;
    }

    public void setForceSecureCookie(boolean forceSecureCookie) {
        this.forceSecureCookie = forceSecureCookie;
    }

    private int clamp(int value, int min, int max, int fallback) {
        if (value <= 0) {
            return fallback;
        }
        return Math.min(max, Math.max(min, value));
    }
}
