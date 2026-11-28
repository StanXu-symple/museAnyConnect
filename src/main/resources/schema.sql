-- 连接器核心配置表
CREATE TABLE IF NOT EXISTS connector_profile (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    type VARCHAR(16) NOT NULL,
    auth_mode VARCHAR(32) NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    config_json TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);

-- API 密钥核心配置表（仅保存随机盐与摘要及访问策略，严禁存储明文密钥或调用日志）
CREATE TABLE IF NOT EXISTS api_key (
    id VARCHAR(32) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    key_prefix VARCHAR(32) NOT NULL,
    salt_b64 VARCHAR(64) NOT NULL,
    secret_hash_b64 VARCHAR(64) NOT NULL,
    scopes VARCHAR(256) NOT NULL,
    allowed_profile_ids TEXT NOT NULL DEFAULT '',
    allowed_cidrs TEXT NOT NULL DEFAULT '',
    rate_limit_rpm INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER,
    revoked_at INTEGER,
    rotated_from_id VARCHAR(32),
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
