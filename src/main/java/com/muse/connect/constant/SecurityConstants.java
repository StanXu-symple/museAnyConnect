package com.muse.connect.constant;

/**
 * 安全认证、会话管理、API 密钥格式、限流响应头、CSRF 防护、密码哈希与脱敏常量类。
 */
public final class SecurityConstants {

    private SecurityConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    /** 首次初始化凭据文件时的默认管理员用户名 */
    public static final String DEFAULT_ADMIN_USERNAME = "admin";
    /** 初始化凭据配置文件键名：管理员用户名 */
    public static final String INIT_PROP_ADMIN_USERNAME = "admin.username";
    /** 初始化凭据配置文件键名：管理员密码 */
    public static final String INIT_PROP_ADMIN_PASSWORD = "admin.password";
    /** 初始化目录 POSIX 权限（仅属主可读写进入） */
    public static final String POSIX_PERM_DIR_OWNER_ONLY = "rwx------";
    /** 初始化凭据文件 POSIX 权限（仅属主可读写） */
    public static final String POSIX_PERM_FILE_OWNER_ONLY = "rw-------";
    /** 连接器配置加密算法名称 */
    public static final String CONFIG_CRYPTO_KEY_ALGORITHM = "AES";
    /** 连接器配置认证加密变换（AES-256-GCM） */
    public static final String CONFIG_CRYPTO_CIPHER = "AES/GCM/NoPadding";
    /** 连接器配置密文版本前缀 */
    public static final String CONFIG_CRYPTO_PREFIX = "enc:v1:";
    /** 连接器配置密文字段分隔符 */
    public static final String CONFIG_CRYPTO_DELIMITER = ":";
    /** 主加密密钥文件头部说明 */
    public static final String MASTER_KEY_HEADER = """
            # MuseAnyConnect 连接器配置主加密密钥（AES-256-GCM，保存在持久化数据卷 data/init/master.key）
            # 警告：请妥善备份并仅保留 0600 权限，切勿随意删除或修改；若丢失将无法解密 SQLite 中已加密的连接器凭据。
            """;
    /** 初始化凭据配置文件中文头部说明 */
    public static final String INIT_CREDENTIALS_HEADER = """
            # MuseAnyConnect 管理员初始化凭据文件（保存在持久化数据卷 data/init 目录下）
            # 首次启动时由程序自动生成高熵随机管理员密码；重启时自动复用本文件。
            # 如需重置密码，请直接修改本文件后重启服务，或删除本文件由程序重启时重新生成。
            # 说明：所有机器中转 API Key 均需登录控制台后前往 /api-keys 页面按最小权限手动签发，程序不再自动生成默认 API Key。
            """;

    /** 机器 API 鉴权请求头名称 */
    public static final String HEADER_API_KEY = "X-Muse-Key";
    /** 浏览器会话调用写操作接口时的 CSRF 请求头名称 */
    public static final String HEADER_CSRF_TOKEN = "X-CSRF-Token";
    /** Web 表单提交的 CSRF 参数名称 */
    public static final String PARAM_CSRF = "_csrf";
    /** 管理员会话 Cookie 名称 */
    public static final String COOKIE_SESSION = "MUSE_SESSION";
    /** 挂在 HttpServletRequest 上的管理员会话属性名 */
    public static final String ATTR_ADMIN_SESSION = "muse.admin.session";
    /** 挂在 HttpServletRequest 上的已认证 API Key 主体属性名 */
    public static final String ATTR_API_KEY_PRINCIPAL = "muse.api.key.principal";

    /** 反向代理来源 IP 请求头 */
    public static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";
    /** 反向代理协议请求头 */
    public static final String HEADER_X_FORWARDED_PROTO = "X-Forwarded-Proto";
    /** 反向代理原始主机请求头 */
    public static final String HEADER_X_FORWARDED_HOST = "X-Forwarded-Host";
    /** 受信任代理转发 Host 头合法格式正则（主机名/IPv4/IPv6 与可选端口，防 CRLF 与路径注入） */
    public static final String SAFE_FORWARDED_HOST_REGEX = "^(\\[[0-9a-fA-F:]+\\]|[a-zA-Z0-9.-]+)(:[0-9]{1,5})?$";
    /** HTTPS 协议标识 */
    public static final String SCHEME_HTTPS = "https";
    /** 限流上限响应头（每分钟最大请求数） */
    public static final String HEADER_RATE_LIMIT = "X-RateLimit-Limit";
    /** 限流当前窗口剩余令牌数响应头 */
    public static final String HEADER_RATE_LIMIT_REMAINING = "X-RateLimit-Remaining";

    /** 禁止 MIME 嗅探响应头名称 */
    public static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    /** 禁止 MIME 嗅探响应头值 */
    public static final String VALUE_NOSNIFF = "nosniff";
    /** 禁止页面嵌入 iframe 响应头名称 */
    public static final String HEADER_FRAME_OPTIONS = "X-Frame-Options";
    /** 拒绝嵌入 iframe 响应头值 */
    public static final String VALUE_DENY = "DENY";
    /** 来源策略响应头名称 */
    public static final String HEADER_REFERRER_POLICY = "Referrer-Policy";
    /** 同源来源策略响应头值 */
    public static final String VALUE_SAME_ORIGIN = "same-origin";
    /** 内容安全策略响应头名称 */
    public static final String HEADER_CSP = "Content-Security-Policy";
    /** 严格纯同源内容安全策略响应头值（完全禁止任何外部脚本与连接） */
    public static final String VALUE_CSP_STRICT =
            "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'self'; "
                    + "form-action 'self'; frame-ancestors 'none'";
    /** 默认内容安全策略响应头值（保持同源与表单限制，同时兼容 Cloudflare 代理自动注入的 Web Analytics 脚本与信标） */
    public static final String VALUE_CSP =
            "default-src 'self'; script-src 'self' 'unsafe-inline' https://static.cloudflareinsights.com; "
                    + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                    + "connect-src 'self' https://cloudflareinsights.com; object-src 'none'; base-uri 'self'; "
                    + "form-action 'self'; frame-ancestors 'none'";
    /** HSTS 强制 HTTPS 传输安全响应头名称 */
    public static final String HEADER_HSTS = "Strict-Transport-Security";
    /** HSTS 响应头值（有效期 1 年，含子域） */
    public static final String VALUE_HSTS = "max-age=31536000; includeSubDomains";
    /** 禁止缓存响应头值 */
    public static final String VALUE_NO_STORE = "no-store";
    /** 会话 Cookie 的 SameSite 策略值 */
    public static final String COOKIE_SAME_SITE_LAX = "Lax";

    /** PBKDF2 编码字符串前缀 */
    public static final String PBKDF2_HASH_PREFIX = "pbkdf2";
    /** PBKDF2 密钥派生算法名称 */
    public static final String PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256";
    /** PBKDF2 编码字段分隔符 */
    public static final String PBKDF2_DELIMITER = "$";
    /** PBKDF2 编码拆分正则 */
    public static final String PBKDF2_SPLIT_REGEX = "\\$";

    /** 托管 API 密钥摘要哈希算法 */
    public static final String HASH_ALGORITHM_SHA256 = "SHA-256";
    /** 托管 API 密钥明文前缀 */
    public static final String API_KEY_PREFIX = "mk_";
    /** 托管 API 密钥分隔符 */
    public static final String API_KEY_DELIMITER = "_";
    /** 托管 API 密钥 ID 字母表（小写字母与数字） */
    public static final String API_KEY_ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    /** 限流按 IP 桶前缀 */
    public static final String RATE_BUCKET_IP_PREFIX = "ip:";
    /** 限流按密钥桶前缀 */
    public static final String RATE_BUCKET_KEY_PREFIX = "key:";
    /** 列表项逗号与空白拆分正则 */
    public static final String LIST_SPLIT_REGEX = "[,;\\r\\n]+";
    /** 列表项规范化拼接分隔符 */
    public static final String LIST_JOIN_DELIMITER = ",";
    /** 逗号分隔符 */
    public static final String COMMA = ",";
    /** CIDR 斜杠分隔符 */
    public static final String CIDR_SLASH = "/";
    /** 通配符标识（表示全部连接器） */
    public static final String WILDCARD_ALL = "*";

    /** 路径变量名：连接器 Profile ID（中转控制器） */
    public static final String PATH_VAR_PROFILE_ID = "profileId";
    /** 路径变量名：资源 ID（连接器控制器） */
    public static final String PATH_VAR_ID = "id";

    /** Scope 编码：X 中转接口 */
    public static final String SCOPE_RELAY_X = "relay:x";
    /** Scope 标签：X 中转接口 */
    public static final String SCOPE_LABEL_RELAY_X = "X 中转调用";
    /** Scope 编码：Telegram 中转接口 */
    public static final String SCOPE_RELAY_TELEGRAM = "relay:telegram";
    /** Scope 标签：Telegram 中转接口 */
    public static final String SCOPE_LABEL_RELAY_TELEGRAM = "Telegram 中转调用";
    /** Scope 编码：SSH 中转接口 */
    public static final String SCOPE_RELAY_SSH = "relay:ssh";
    /** Scope 标签：SSH 中转接口 */
    public static final String SCOPE_LABEL_RELAY_SSH = "SSH / SFTP 中转调用";
    /** Scope 编码：只读连接器与运行状态 */
    public static final String SCOPE_CONNECTORS_READ = "connectors:read";
    /** Scope 标签：只读连接器与运行状态 */
    public static final String SCOPE_LABEL_CONNECTORS_READ = "只读连接器列表、测试与状态";
    /** Scope 编码：读取 AI 接口文档 */
    public static final String SCOPE_AI_DOCS = "ai:docs";
    /** Scope 标签：读取 AI 接口文档 */
    public static final String SCOPE_LABEL_AI_DOCS = "AI 接口文档 (llms.txt / catalog)";

    /** 客户端 IP 缺失时的默认占位标识 */
    public static final String UNKNOWN_CLIENT_IP = "unknown";
    /** 敏感配置字段脱敏占位符 */
    public static final String SECRET_MASK = "****";

    /** 过滤器鉴权失败 JSON 响应模板 */
    public static final String FILTER_JSON_ERROR_FMT = "{\"success\":false,\"statusCode\":%d,\"error\":\"%s\"}";
}
