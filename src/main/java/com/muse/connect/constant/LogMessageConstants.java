package com.muse.connect.constant;

/**
 * 系统运行日志模板常量类。
 * 集中管理 SLF4J 日志输出消息模板，避免在业务类中分散硬编码日志字符串。
 */
public final class LogMessageConstants {

    private LogMessageConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    /** 管理员登录认证启用（内存派生 PBKDF2 模式） */
    public static final String AUTH_ENABLED_IN_MEMORY_HASH =
            "Admin login authentication ENABLED for user '{}' (loaded from {} and hashed in memory via PBKDF2-HMAC-SHA256).";
    /** 首次启动自动生成初始化凭据文件提示 */
    public static final String INIT_CREDENTIALS_GENERATED_INFO =
            "Generated initial random admin password and bootstrap API key at '{}'. Inspect this file inside your mounted data volume to sign in.";
    /** 启动时加载已有初始化凭据文件提示 */
    public static final String INIT_CREDENTIALS_LOADED_INFO =
            "Loaded persisted bootstrap credentials from '{}'.";
    /** 首次启动自动生成配置主加密密钥提示 */
    public static final String MASTER_KEY_GENERATED_INFO =
            "Generated AES-256-GCM connector config master key at '{}' (0600). Back up this file together with SQLite volume.";
    /** 启动时加载已有配置主加密密钥提示 */
    public static final String MASTER_KEY_LOADED_INFO =
            "Loaded persisted AES-256-GCM connector config master key from '{}'.";
    /** 自动将旧版明文连接器配置迁移为 AES-256-GCM 密文日志 */
    public static final String CONFIG_PLAINTEXT_MIGRATED_INFO =
            "Encrypted {} legacy plaintext connector config record(s) in SQLite using AES-256-GCM.";
    /** 管理员登录失败过多触发 IP 临时锁定 */
    public static final String AUTH_IP_LOCKED_WARN =
            "Admin login temporarily locked for IP '{}' after {} failed attempts.";
    /** API 鉴权失败过多触发 IP 临时锁定 */
    public static final String API_AUTH_IP_LOCKED_WARN =
            "API authentication temporarily locked for IP '{}' after {} failed attempts.";
    /** 启用初始化引导 API Key 提示 */
    public static final String API_BOOTSTRAP_KEY_INFO =
            "Bootstrap API key from '{}' is active (restricted to data-plane scopes only; admin management endpoints are blocked). You can also issue scoped keys via /api-keys.";
    /** 未启用初始化引导 API Key 提示 */
    public static final String API_BOOTSTRAP_KEY_DISABLED_INFO =
            "Bootstrap API key is empty in '{}'; API machine access uses managed keys from /api-keys (loaded {} active key(s)).";
    /** API 密钥签发日志 */
    public static final String API_KEY_CREATED_INFO =
            "Issued new API key '{}' (prefix={}, scopes={}, profiles={}, ttlDays={}).";
    /** API 密钥轮换日志 */
    public static final String API_KEY_ROTATED_INFO =
            "Rotated API key '{}' -> new prefix '{}' (graceHours={}).";
    /** API 密钥吊销日志 */
    public static final String API_KEY_REVOKED_INFO =
            "Revoked API key '{}' (id={}).";
    /** 无法初始化 X 网页上下文告警 */
    public static final String X_WEB_CONTEXT_INIT_WARN =
            "Unable to initialize X web context from {}: {}";
}
