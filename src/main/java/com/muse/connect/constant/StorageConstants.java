package com.muse.connect.constant;

/**
 * SQLite 存储表结构、SQL 语句、配置属性键及连接器 ID 规则常量类。
 */
public final class StorageConstants {

    private StorageConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // =========================================================================
    // 1. Spring 配置属性前缀与键名
    // =========================================================================

    /** 中转配置属性前缀 */
    public static final String PREFIX_MUSE_RELAY = "muse.relay";
    /** 管理员认证配置属性前缀 */
    public static final String PREFIX_MUSE_AUTH = "muse.auth";
    /** API 安全防护配置属性前缀 */
    public static final String PREFIX_MUSE_SECURITY = "muse.security";
    /** 数据根目录属性键 */
    public static final String PROP_DATA_DIR = "muse.data.dir";
    /** 初始化凭据目录属性键 */
    public static final String PROP_INIT_DIR = "muse.data.init-dir";
    /** SQLite 目录属性键 */
    public static final String PROP_SQLITE_DIR = "muse.data.sqlite-dir";
    /** 日志目录属性键 */
    public static final String PROP_LOG_DIR = "muse.data.log-dir";
    /** Spring 数据源 URL 属性键 */
    public static final String PROP_DATASOURCE_URL = "spring.datasource.url";

    /** 默认数据根目录路径 */
    public static final String DEFAULT_DATA_DIR = "./data";
    /** 初始化目录子目录名 */
    public static final String INIT_SUBDIR = "init";
    /** 初始化凭据配置文件名 */
    public static final String INIT_CREDENTIALS_FILENAME = "credentials.properties";
    /** 连接器配置主加密密钥文件名（32 字节 AES-256 密钥） */
    public static final String INIT_MASTER_KEY_FILENAME = "master.key";
    /** SQLite WAL 附属文件后缀 */
    public static final String SQLITE_WAL_SUFFIX = "-wal";
    /** SQLite SHM 附属文件后缀 */
    public static final String SQLITE_SHM_SUFFIX = "-shm";

    // =========================================================================
    // 2. SQLite JDBC URL 解析常量
    // =========================================================================

    public static final String SQLITE_JDBC_PREFIX = "jdbc:sqlite:";
    public static final String SQLITE_MEMORY_TARGET = ":memory:";
    public static final String SQLITE_FILE_MEMORY_PREFIX = "file::memory:";
    public static final String SQLITE_FILE_PREFIX = "file:";

    // =========================================================================
    // 3. 数据库列名
    // =========================================================================

    public static final String COL_ID = "id";
    public static final String COL_NAME = "name";
    public static final String COL_TYPE = "type";
    public static final String COL_AUTH_MODE = "auth_mode";
    public static final String COL_ENABLED = "enabled";
    public static final String COL_CONFIG_JSON = "config_json";
    public static final String COL_UPDATED_AT = "updated_at";
    public static final String COL_KEY_PREFIX = "key_prefix";
    public static final String COL_SALT_B64 = "salt_b64";
    public static final String COL_SECRET_HASH_B64 = "secret_hash_b64";
    public static final String COL_SCOPES = "scopes";
    public static final String COL_ALLOWED_PROFILE_IDS = "allowed_profile_ids";
    public static final String COL_ALLOWED_CIDRS = "allowed_cidrs";
    public static final String COL_RATE_LIMIT_RPM = "rate_limit_rpm";
    public static final String COL_EXPIRES_AT = "expires_at";
    public static final String COL_REVOKED_AT = "revoked_at";
    public static final String COL_ROTATED_FROM_ID = "rotated_from_id";
    public static final String COL_CREATED_AT = "created_at";

    // =========================================================================
    // 4. SQL 语句
    // =========================================================================

    /** 查询全部连接器配置（按更新时间倒序） */
    public static final String SQL_FIND_ALL =
            "SELECT id, name, type, auth_mode, enabled, config_json, updated_at FROM connector_profile ORDER BY updated_at DESC";
    /** 按主键查询连接器配置 */
    public static final String SQL_FIND_BY_ID =
            "SELECT id, name, type, auth_mode, enabled, config_json, updated_at FROM connector_profile WHERE id = ?";
    /** 更新已有连接器配置 */
    public static final String SQL_UPDATE =
            "UPDATE connector_profile SET name = ?, type = ?, auth_mode = ?, enabled = ?, config_json = ?, updated_at = ? WHERE id = ?";
    /** 插入新连接器配置 */
    public static final String SQL_INSERT =
            "INSERT INTO connector_profile (id, name, type, auth_mode, enabled, config_json, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)";
    /** 按主键删除连接器配置 */
    public static final String SQL_DELETE_BY_ID =
            "DELETE FROM connector_profile WHERE id = ?";
    /** 统计全部连接器总数 */
    public static final String SQL_COUNT =
            "SELECT COUNT(*) FROM connector_profile";
    /** 统计已启用连接器总数 */
    public static final String SQL_COUNT_ENABLED =
            "SELECT COUNT(*) FROM connector_profile WHERE enabled = 1";
    /** 统计连接器表有效数据字节数 */
    public static final String SQL_QUERY_DB_DATA_BYTES =
            "SELECT COALESCE(SUM(LENGTH(CAST(id AS BLOB)) + LENGTH(CAST(name AS BLOB)) + LENGTH(CAST(type AS BLOB)) + LENGTH(CAST(auth_mode AS BLOB)) + LENGTH(CAST(config_json AS BLOB)) + 9), 0) FROM connector_profile";

    /** 查询全部 API 密钥配置（按创建时间倒序） */
    public static final String SQL_API_KEY_FIND_ALL =
            "SELECT id, name, key_prefix, salt_b64, secret_hash_b64, scopes, allowed_profile_ids, allowed_cidrs, rate_limit_rpm, expires_at, revoked_at, rotated_from_id, created_at, updated_at FROM api_key ORDER BY created_at DESC";
    /** 按主键查询 API 密钥配置 */
    public static final String SQL_API_KEY_FIND_BY_ID =
            "SELECT id, name, key_prefix, salt_b64, secret_hash_b64, scopes, allowed_profile_ids, allowed_cidrs, rate_limit_rpm, expires_at, revoked_at, rotated_from_id, created_at, updated_at FROM api_key WHERE id = ?";
    /** 插入新 API 密钥配置 */
    public static final String SQL_API_KEY_INSERT =
            "INSERT INTO api_key (id, name, key_prefix, salt_b64, secret_hash_b64, scopes, allowed_profile_ids, allowed_cidrs, rate_limit_rpm, expires_at, revoked_at, rotated_from_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    /** 更新 API 密钥过期或吊销时间 */
    public static final String SQL_API_KEY_UPDATE_LIFECYCLE =
            "UPDATE api_key SET expires_at = ?, revoked_at = ?, updated_at = ? WHERE id = ?";
    /** 按主键删除 API 密钥配置 */
    public static final String SQL_API_KEY_DELETE_BY_ID =
            "DELETE FROM api_key WHERE id = ?";

    // =========================================================================
    // 5. 连接器 ID 正则与生成规则
    // =========================================================================

    /** 连接器 ID 合法字符正则 */
    public static final String CONNECTOR_ID_PATTERN = "^[a-zA-Z0-9_-]{0,64}$";
    /** 替换非字母数字为连字符的正则 */
    public static final String SLUG_NON_ALNUM_REGEX = "[^a-z0-9]+";
    /** 去除首尾连字符的正则 */
    public static final String SLUG_EDGE_HYPHEN_REGEX = "^-+|-+$";
    /** 连字符 */
    public static final String HYPHEN = "-";
}
