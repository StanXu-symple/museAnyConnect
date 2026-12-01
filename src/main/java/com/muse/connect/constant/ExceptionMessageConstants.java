package com.muse.connect.constant;

/**
 * 异常消息、参数校验文案与失败错误提示常量类。
 * 集中管理所有 Exception 抛出的错误消息、Bean Validation 注解校验提示、鉴权失败响应及中转失败提示。
 */
public final class ExceptionMessageConstants {

    private ExceptionMessageConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // =========================================================================
    // 1. Bean Validation 字段校验消息（ConnectorProfile）
    // =========================================================================

    /** 连接器 ID 格式非法提示 */
    public static final String VALIDATION_ID_PATTERN = "ID only allows letters, digits, '-' and '_'";
    /** 连接器名称必填提示 */
    public static final String VALIDATION_NAME_REQUIRED = "Name is required";
    /** 连接器名称长度超限提示 */
    public static final String VALIDATION_NAME_MAX_LENGTH = "Name must be <= 64 characters";
    /** 连接器类型必填提示 */
    public static final String VALIDATION_TYPE_REQUIRED = "Connector type is required";
    /** 认证方式必填提示 */
    public static final String VALIDATION_AUTH_MODE_REQUIRED = "Auth mode is required";

    // =========================================================================
    // 2. 鉴权过滤器与管理员认证异常消息
    // =========================================================================

    /** 缺少或无效的 X-CSRF-Token 请求头 */
    public static final String AUTH_INVALID_CSRF_HEADER = "Invalid or missing X-CSRF-Token header";
    /** 缺少或无效的 X-Muse-Key 请求头 */
    public static final String AUTH_INVALID_API_KEY = "Invalid or missing X-Muse-Key header";
    /** 未认证访问提示 */
    public static final String AUTH_REQUIRED = "Authentication required. Please log in or configure X-Muse-Key";
    /** 无效 CSRF 令牌（Web 控制台） */
    public static final String AUTH_INVALID_CSRF_TOKEN = "Invalid CSRF token";
    /** API Key 已过期提示 */
    public static final String AUTH_API_KEY_EXPIRED = "API key has expired";
    /** API Key 已吊销提示 */
    public static final String AUTH_API_KEY_REVOKED = "API key has been revoked";
    /** API Key 所在来源 IP 不在允许白名单范围内 */
    public static final String AUTH_API_IP_NOT_ALLOWED = "Client IP is not allowed by API allowlist policy";
    /** 管理面接口禁止普通 API Key 访问 */
    public static final String AUTH_ADMIN_SESSION_REQUIRED =
            "Admin session required; connector management and raw export endpoints are forbidden for API keys";
    /** API Key 缺少调用该接口所需的 Scope 权限模板 */
    public static final String AUTH_API_KEY_SCOPE_FORBIDDEN_FMT = "API key lacks required scope: %s";
    /** API Key 未授权访问指定的连接器 Profile ID 模板 */
    public static final String AUTH_API_KEY_PROFILE_FORBIDDEN_FMT = "API key is not allowed to access connector profile: %s";
    /** API 认证失败次数过多触发 IP 锁定提示模板 */
    public static final String AUTH_API_IP_LOCKED_FMT =
            "Too many failed API authentication attempts; client IP temporarily locked for %d seconds";
    /** API 请求触发速率限制提示模板 */
    public static final String AUTH_API_RATE_LIMITED_FMT =
            "API rate limit exceeded; retry after %d seconds";
    /** 非法 IP 或 CIDR 格式提示模板 */
    public static final String SECURITY_INVALID_CIDR_FMT = "无效的 IP 或 CIDR 规则: %s";
    /** API Key 名称必填提示 */
    public static final String API_KEY_NAME_REQUIRED = "API 密钥名称不能为空";
    /** API Key 名称超长提示 */
    public static final String API_KEY_NAME_TOO_LONG = "API 密钥名称不能超过 64 个字符";
    /** API Key 至少选择一个 Scope 提示 */
    public static final String API_KEY_SCOPE_REQUIRED = "请至少选择一个权限范围 (Scope)";
    /** API Key 找不到提示前缀 */
    public static final String API_KEY_NOT_FOUND_PREFIX = "API key not found: ";
    /** API Key 已处于吊销状态无法轮换 */
    public static final String API_KEY_CANNOT_ROTATE_REVOKED = "已吊销的 API 密钥无法直接轮换，请新建密钥";
    /** API Key ID 分配失败异常 */
    public static final String API_KEY_ID_ALLOCATION_FAILED = "Failed to allocate unique API key ID";
    /** 初始化凭据目录或文件读写失败前缀 */
    public static final String INIT_CREDENTIALS_IO_FAILED_PREFIX = "Failed to initialize or read bootstrap credentials file: ";
    /** 已有初始化凭据文件缺少管理员密码提示前缀 */
    public static final String INIT_CREDENTIALS_PASSWORD_MISSING_PREFIX =
            "Bootstrap credentials file is missing non-blank admin.password: ";
    /** 主加密密钥文件读写失败前缀 */
    public static final String MASTER_KEY_IO_FAILED_PREFIX = "Failed to initialize or read config master key file: ";
    /** 主加密密钥格式或长度非法提示前缀 */
    public static final String MASTER_KEY_INVALID_PREFIX = "Invalid AES-256 master key in file: ";
    /** 连接器配置加密失败前缀 */
    public static final String CONFIG_ENCRYPT_FAILED_PREFIX = "Failed to encrypt connector config for id=";
    /** 连接器配置解密失败前缀 */
    public static final String CONFIG_DECRYPT_FAILED_PREFIX = "Failed to decrypt connector config for id=";
    /** 禁止自定义非官方 API Base URL 提示模板 */
    public static final String OUTBOUND_CUSTOM_BASE_URL_FORBIDDEN_FMT =
            "不允许自定义非官方 API Base URL（%s）；该连接器仅允许直连官方 HTTPS 端点: %s";
    /** 禁止覆盖本机侧车地址提示 */
    public static final String OUTBOUND_BRIDGE_OVERRIDE_FORBIDDEN =
            "不允许自定义或逐请求覆盖 tg-user-bridge 侧车地址；侧车仅允许连接本机固定端点 http://127.0.0.1:8081";
    /** 侧车服务端配置必须钉死本机 127.0.0.1:8081 提示模板 */
    public static final String OUTBOUND_BRIDGE_CONFIG_INVALID_FMT =
            "tg-user-bridge 侧车配置非法（%s）：仅允许固定本机端点 http://127.0.0.1:8081（禁止修改主机、端口或附加路径）";
    /** 侧车请求路径不在白名单内提示前缀 */
    public static final String OUTBOUND_BRIDGE_PATH_FORBIDDEN_PREFIX = "不允许访问未在白名单内的侧车路径: ";
    /** 侧车传输层二次校验发现未钉死目标 URI 提示前缀 */
    public static final String OUTBOUND_BRIDGE_URI_NOT_PINNED_PREFIX = "Bridge transport rejected unpinned URI: ";
    /** 不允许的 HTTP 方法提示前缀 */
    public static final String OUTBOUND_HTTP_METHOD_NOT_ALLOWED_PREFIX = "Unsupported HTTP method: ";
    /** 非法的出站请求路径提示前缀 */
    public static final String OUTBOUND_INVALID_PATH_PREFIX = "Invalid outbound request path: ";
    /** 出站目标不在官方 HTTPS 白名单内提示前缀 */
    public static final String OUTBOUND_TARGET_NOT_ALLOWED_PREFIX = "Outbound target is not allowed by official HTTPS policy: ";
    /** 出站 DNS 解析命中私网或元数据 IP 拦截提示模板 */
    public static final String OUTBOUND_DNS_BLOCKED_FMT = "Outbound DNS resolution blocked non-public IP '%s' for host '%s'";
    /** 本机侧车通道禁止解析非 127.0.0.1 主机提示前缀 */
    public static final String OUTBOUND_BRIDGE_DNS_BLOCKED_PREFIX = "Bridge channel only permits literal 127.0.0.1, rejected host: ";
    /** 代理主机命中禁止地址提示前缀 */
    public static final String OUTBOUND_PROXY_HOST_BLOCKED_PREFIX = "代理主机地址不允许指向云元数据或非法主机: ";
    /** 禁止在连接器表单或请求体中自定义出站代理提示 */
    public static final String OUTBOUND_CONNECTOR_PROXY_FORBIDDEN =
            "出于防 SSRF 保护，禁止在连接器配置或接口请求中自定义 proxyHost / proxyPort；如需代理请由运维在服务端配置 MUSE_OUTBOUND_PROXY_URL";
    /** 服务端静态出站代理配置格式非法提示模板 */
    public static final String OUTBOUND_SERVER_PROXY_INVALID_FMT =
            "服务端静态代理 MUSE_OUTBOUND_PROXY_URL 配置非法（%s）：仅允许 http://<主机>:<端口>（不带路径/查询参数，且禁止指向云元数据地址）";
    /** 上游响应体超过最大允许字节数提示模板 */
    public static final String OUTBOUND_RESPONSE_TOO_LARGE_FMT = "Upstream response body exceeded limit of %d bytes";
    /** 上游传输错误分类摘要：连接失败 */
    public static final String SAFE_ERR_UPSTREAM_CONNECT = "upstream connection error";
    /** 上游传输错误分类摘要：请求超时 */
    public static final String SAFE_ERR_UPSTREAM_TIMEOUT = "upstream timeout";
    /** 上游传输错误分类摘要：DNS 解析失败 */
    public static final String SAFE_ERR_UPSTREAM_DNS = "upstream DNS error";
    /** 上游传输错误分类摘要：响应体超限或传输异常 */
    public static final String SAFE_ERR_UPSTREAM_TRANSPORT = "upstream transport error";
    /** 全局 400 非法参数脱敏提示 */
    public static final String GLOBAL_BAD_REQUEST = "Invalid request parameter";
    /** 全局 500 内部异常脱敏提示 */
    public static final String GLOBAL_INTERNAL_ERROR = "Internal server error";
    /** SSH 安全错误分类：主机密钥校验失败 */
    public static final String SAFE_ERR_SSH_HOST_KEY = "host key verification failed";
    /** SSH 安全错误分类：认证失败 */
    public static final String SAFE_ERR_SSH_AUTH = "authentication failed";
    /** SSH 安全错误分类：连接失败 */
    public static final String SAFE_ERR_SSH_CONNECT = "connection failed";
    /** SSH 安全错误分类：超时 */
    public static final String SAFE_ERR_SSH_TIMEOUT = "operation timed out";
    /** SSH 安全错误分类：远端通道/文件访问异常 */
    public static final String SAFE_ERR_SSH_REMOTE = "remote channel or file access error";
    /** Web 控制台 JSON 导入解析失败安全提示 */
    public static final String WEB_JSON_IMPORT_INVALID = "JSON 格式无效，请检查导入内容";
    /** X 载荷序列化失败安全提示 */
    public static final String X_SERIALIZE_PAYLOAD_FAILED = "Failed to serialize X request payload";
    /** Telegram 侧车请求超时安全提示模板（不透出底层异常细节） */
    public static final String TELEGRAM_BRIDGE_TIMEOUT_SAFE_FMT =
            "连接 Telegram 侧车服务超时（%s），请检查侧车状态与网络连通性";
    /** Telegram 侧车传输失败安全提示 */
    public static final String TELEGRAM_BRIDGE_TRANSPORT_FAILED = "Telegram 侧车通信异常，请检查服务端日志";
    /** Telegram Bot Token 路径脱敏正则 */
    public static final String TELEGRAM_BOT_TOKEN_LOG_REGEX = "/bot[^/\\s]+/";
    /** Telegram Bot Token 日志脱敏替换值 */
    public static final String TELEGRAM_BOT_TOKEN_LOG_MASK = "/bot****/";

    /** 密码为空异常 */
    public static final String AUTH_PASSWORD_BLANK = "Password must not be blank";
    /** PBKDF2 迭代次数下限提示前缀 */
    public static final String AUTH_PBKDF2_ITERATIONS_MIN_PREFIX = "PBKDF2 iterations must be at least ";
    /** PBKDF2 算法不可用异常 */
    public static final String AUTH_PBKDF2_UNAVAILABLE = "PBKDF2WithHmacSHA256 is unavailable in this JVM";
    /** 预哈希密码格式非法异常 */
    public static final String AUTH_INVALID_HASH_FORMAT =
            "Invalid muse.auth.password-hash format. Expected: pbkdf2$<iterations>$<saltBase64>$<hashBase64>";
    /** 预哈希迭代次数非法异常 */
    public static final String AUTH_INVALID_HASH_ITERATIONS = "Invalid PBKDF2 iteration count in muse.auth.password-hash";
    /** 预哈希迭代次数过低前缀 */
    public static final String AUTH_HASH_ITERATIONS_MIN_PREFIX = "PBKDF2 iteration count must be >= ";
    /** 预哈希盐值或摘要长度非法 */
    public static final String AUTH_INVALID_SALT_OR_HASH_LEN = "Invalid salt or hash length in muse.auth.password-hash";
    /** 控制台登录失败提示 */
    public static final String WEB_LOGIN_INVALID = "用户名或密码错误，请重试。";

    // =========================================================================
    // 3. 连接器管理与存储异常消息
    // =========================================================================

    /** 连接器配置未找到前缀 */
    public static final String CONNECTOR_NOT_FOUND_PREFIX = "Connector profile not found: ";
    /** 连接器类型不匹配模板（依次填入 id、实际类型、期望类型） */
    public static final String CONNECTOR_TYPE_MISMATCH_FMT = "Connector '%s' is of type %s, expected %s";
    /** 连接器已禁用模板（填入 id） */
    public static final String CONNECTOR_DISABLED_FMT = "Connector '%s' is currently disabled";
    /** 连接器类型与认证方式必填 */
    public static final String CONNECTOR_TYPE_AND_AUTH_REQUIRED = "Connector type and authMode are required";
    /** 认证方式与连接器类型不兼容模板 */
    public static final String CONNECTOR_AUTH_NOT_SUPPORTED_FMT = "AuthMode %s is not supported for type %s";
    /** 连接器 config 必填 */
    public static final String CONNECTOR_CONFIG_REQUIRED = "Connector config is required";
    /** X Bearer Token 必填 */
    public static final String CONNECTOR_X_BEARER_REQUIRED = "bearerToken is required for X BEARER_TOKEN";
    /** X OAuth 1.0a 四元组必填 */
    public static final String CONNECTOR_X_OAUTH1A_REQUIRED =
            "apiKey, apiSecret, accessToken and accessTokenSecret are required for X OAUTH1A";
    /** X Cookie 凭据必填 */
    public static final String CONNECTOR_X_COOKIE_REQUIRED = "authToken and ct0 are required for X COOKIE_AUTH";
    /** Telegram Bot Token 必填 */
    public static final String CONNECTOR_TELEGRAM_BOT_TOKEN_REQUIRED = "botToken is required for Telegram BOT_TOKEN";
    /** Telegram 个人账号 MTProto 凭据必填 */
    public static final String CONNECTOR_TELEGRAM_USER_SESSION_REQUIRED =
            "telegramApiId, telegramApiHash and telegramSession are required for Telegram USER_SESSION";
    /** SSH 主机与用户名必填 */
    public static final String CONNECTOR_SSH_HOST_USER_REQUIRED = "host and username are required for SSH";
    /** SSH 密码认证必填 */
    public static final String CONNECTOR_SSH_PASSWORD_REQUIRED = "password is required for SSH PASSWORD mode";
    /** SSH 私钥认证必填 */
    public static final String CONNECTOR_SSH_PRIVATE_KEY_REQUIRED = "privateKey is required for SSH PRIVATE_KEY mode";
    /** API 禁止导出明文凭据 */
    public static final String API_RAW_EXPORT_DISABLED = "Raw credential export is disabled (MUSE_ALLOW_RAW_EXPORT=false)";
    /** Web 控制台禁止导出明文凭据 */
    public static final String WEB_RAW_EXPORT_DISABLED = "当前配置已禁止导出明文凭据 (MUSE_ALLOW_RAW_EXPORT=false)";
    /** Web 控制台连接名称必填 */
    public static final String WEB_CONNECTOR_NAME_REQUIRED = "连接名称不能为空";
    /** Web 控制台 JSON 导入失败前缀 */
    public static final String WEB_JSON_IMPORT_FAILED_PREFIX = "JSON 导入失败: ";
    /** 数据目录创建失败前缀 */
    public static final String DATA_DIR_CREATE_FAILED_PREFIX = "Failed to create data directory: ";
    /** 反序列化连接器配置失败前缀 */
    public static final String REPO_DESERIALIZE_FAILED_PREFIX = "Failed to deserialize connector config for id=";
    /** 序列化连接器配置失败 */
    public static final String REPO_INVALID_CONFIG = "Invalid connector config";

    // =========================================================================
    // 4. X (Twitter) 中转与签名异常消息
    // =========================================================================

    /** 推文正文或媒体至少提供一项 */
    public static final String X_TWEET_TEXT_REQUIRED = "Tweet text or media is required";
    /** X 媒体图片数据缺失 */
    public static final String X_MEDIA_DATA_REQUIRED = "Image file or dataBase64 is required";
    /** X 媒体 Base64 编码格式非法 */
    public static final String X_MEDIA_INVALID_BASE64 = "Invalid Base64 image data";
    /** X 媒体不支持的图片类型或文件头魔数不合法 */
    public static final String X_MEDIA_UNSUPPORTED_TYPE =
            "Unsupported image format; only JPEG, PNG, WEBP and GIF with valid image headers are allowed";
    /** X 媒体声明的 mediaType 与实际图片内容不一致 */
    public static final String X_MEDIA_TYPE_MISMATCH_FMT =
            "Declared mediaType '%s' does not match actual image content '%s'";
    /** X 媒体文件超过大小上限模板 */
    public static final String X_MEDIA_TOO_LARGE_FMT =
            "Image size exceeds limit (%d bytes max for %s)";
    /** X 单条推文媒体数量超过上限 */
    public static final String X_MEDIA_COUNT_EXCEEDED = "At most 4 images can be attached to a single tweet";
    /** X 单条推文禁止混发 GIF 与其他图片 */
    public static final String X_MEDIA_GIF_MIX_FORBIDDEN = "An animated GIF cannot be combined with other media in a single tweet";
    /** X mediaId 格式非法 */
    public static final String X_MEDIA_ID_INVALID = "Invalid mediaId; expected numeric X media ID";
    /** X 图片 Alt 文本超长 */
    public static final String X_MEDIA_ALT_TEXT_TOO_LONG = "Image altText must be <= 1000 characters";
    /** X 媒体上传初始化未返回 media_id */
    public static final String X_MEDIA_UPLOAD_NO_ID = "X media upload did not return a media ID";
    /** X 媒体异步处理失败 */
    public static final String X_MEDIA_PROCESSING_FAILED = "X media processing failed on upstream server";
    /** X 媒体异步处理超时 */
    public static final String X_MEDIA_PROCESSING_TIMEOUT = "X media processing timed out";
    /** X 媒体 multipart 文件读取失败 */
    public static final String X_MEDIA_READ_FAILED = "Failed to read uploaded image file";
    /** 搜索关键字必填 */
    public static final String X_SEARCH_QUERY_REQUIRED = "Search query is required";
    /** 用户名必填 */
    public static final String X_USERNAME_REQUIRED = "Username is required";
    /** Bearer Token 缺失 */
    public static final String X_BEARER_TOKEN_MISSING = "Bearer token is missing";
    /** 不支持的 X 认证方式前缀 */
    public static final String X_UNSUPPORTED_AUTH_MODE_PREFIX = "Unsupported auth mode for X: ";
    /** X API 路径必填 */
    public static final String X_API_PATH_REQUIRED = "API path is required (e.g. /2/users/me)";
    /** X 请求负载序列化失败前缀 */
    public static final String X_SERIALIZE_PAYLOAD_FAILED_PREFIX = "Failed to serialize X request payload: ";
    /** X 接口返回非 2xx 状态码前缀 */
    public static final String X_API_RETURNED_HTTP_PREFIX = "X API returned HTTP ";
    /** X 中转异常失败前缀 */
    public static final String X_RELAY_FAILED_PREFIX = "X relay failed: ";
    /** OAuth 1.0a 签名计算失败 */
    public static final String OAUTH1_SIGN_FAILED = "Failed to compute OAuth1 HMAC-SHA1 signature";
    /** X 引导页返回异常 HTTP 状态码前缀 */
    public static final String X_BOOTSTRAP_HTTP_PREFIX = "Bootstrap page returned HTTP ";
    /** X 重定向页返回异常 HTTP 状态码前缀 */
    public static final String X_REDIRECT_HTTP_PREFIX = "Redirect page returned HTTP ";
    /** X 迁移接口返回异常 HTTP 状态码前缀 */
    public static final String X_MIGRATE_HTTP_PREFIX = "Migrate endpoint returned HTTP ";
    /** 未找到 X 校验密钥 meta 标签 */
    public static final String X_VK_META_NOT_FOUND = "X verification key meta tag not found";
    /** X 校验密钥过短 */
    public static final String X_VK_TOO_SHORT = "X verification key is too short";
    /** 未找到 X SVG 动画数据 */
    public static final String X_SVG_ANIM_NOT_FOUND = "X SVG animation data not found";
    /** X SVG 动画路径格式异常 */
    public static final String X_SVG_ANIM_MALFORMED = "X SVG animation path is malformed";
    /** 未找到 X 网页脚本地址 */
    public static final String X_SCRIPT_URLS_NOT_FOUND = "X web script URLs not found";
    /** X 网页会话未登录或已失效 */
    public static final String X_WEB_LOGGED_OUT = "Logged-out X web app (auth_token or ct0 may be invalid/expired)";
    /** 签名脚本请求返回异常状态码前缀 */
    public static final String X_SIGNING_SCRIPT_HTTP_PREFIX = "Signing script returned HTTP ";
    /** 未在网页脚本包中找到签名脚本引用 */
    public static final String X_SIGNING_SCRIPT_REF_NOT_FOUND = "X signing script reference not found in web bundles";
    /** 未在脚本中提取到签名索引 */
    public static final String X_SIGNING_INDICES_NOT_FOUND = "X signing indices not found in script";
    /** SHA-256 算法不可用 */
    public static final String SHA256_UNAVAILABLE = "SHA-256 unavailable";

    // =========================================================================
    // 5. Telegram 中转异常消息
    // =========================================================================

    /** Telegram chatId 缺失 */
    public static final String TELEGRAM_CHAT_ID_REQUIRED = "chatId is required (no defaultChatId configured)";
    /** Telegram 消息正文缺失 */
    public static final String TELEGRAM_TEXT_REQUIRED = "Message text is required";
    /** Telegram Bot API 方法名非法 */
    public static final String TELEGRAM_INVALID_METHOD_NAME = "Invalid Telegram Bot API method name";
    /** Telegram Bot API 方法不在安全白名单内提示模板 */
    public static final String TELEGRAM_METHOD_NOT_ALLOWED_FMT =
            "Telegram Bot API method '%s' is not allowed by security allowlist";
    /** Telegram Bot 配置的 allowedBotMethods 包含非法或管理类方法提示模板 */
    public static final String TELEGRAM_ALLOWED_METHODS_CONFIG_INVALID_FMT =
            "Telegram Bot 方法白名单包含不允许的方法（%s）：仅允许安全业务方法子集，禁止 setWebhook/logOut 等管理类方法";
    /** Telegram botToken 缺失 */
    public static final String TELEGRAM_BOT_TOKEN_MISSING = "Telegram botToken is missing";
    /** Telegram API 返回错误 */
    public static final String TELEGRAM_API_ERROR = "Telegram API returned error";
    /** Telegram 中转异常失败前缀 */
    public static final String TELEGRAM_RELAY_FAILED_PREFIX = "Telegram relay failed: ";
    /** Telegram 个人账号模式专用接口提示 */
    public static final String TELEGRAM_USER_SESSION_ONLY =
            "This endpoint requires a Telegram USER_SESSION (MTProto) connector profile";
    /** Telegram Bot 模式专用接口提示 */
    public static final String TELEGRAM_BOT_TOKEN_ONLY =
            "This endpoint requires a Telegram BOT_TOKEN connector profile";
    /** Telegram 个人账号 MTProto 凭据缺失 */
    public static final String TELEGRAM_USER_CREDENTIALS_MISSING =
            "Telegram USER_SESSION credentials (telegramApiId, telegramApiHash, telegramSession) are incomplete";
    /** Telegram 消息 ID 必填 */
    public static final String TELEGRAM_MESSAGE_ID_REQUIRED = "messageId must be a positive integer";
    /** Telegram 消息 ID 列表必填 */
    public static final String TELEGRAM_MESSAGE_IDS_REQUIRED = "messageIds must not be empty";
    /** Telegram 搜索关键词必填 */
    public static final String TELEGRAM_SEARCH_QUERY_REQUIRED = "Search query is required";
    /** Telegram 转发来源和目标会话必填 */
    public static final String TELEGRAM_FORWARD_CHATS_REQUIRED = "fromChatId and toChatId are required for forwarding";
    /** Telegram 桥接服务返回错误前缀 */
    public static final String TELEGRAM_BRIDGE_ERROR_PREFIX = "Telegram user bridge returned error: ";
    /** Telegram 交互登录必填参数校验 */
    public static final String TELEGRAM_AUTH_START_REQUIRED = "apiId, apiHash and phone are required";
    /** Telegram 交互登录校验参数缺失 */
    public static final String TELEGRAM_AUTH_VERIFY_REQUIRED = "loginId is required";
    /** Telegram 二维码登录必填参数校验 */
    public static final String TELEGRAM_QR_START_REQUIRED = "apiId and apiHash are required";
    /** Telegram 二维码轮询必填参数校验 */
    public static final String TELEGRAM_QR_POLL_REQUIRED = "qrLoginId is required";
    /** QR 编码文本为空异常 */
    public static final String QR_TEXT_EMPTY = "QR 编码内容不能为空";
    /** QR 编码文本超长异常前缀 */
    public static final String QR_TEXT_TOO_LONG_PREFIX = "QR 编码内容超过最大支持长度（180 字节）: ";
    /** Telegram 侧车地址格式非法提示模板 */
    public static final String TELEGRAM_BRIDGE_URL_INVALID_FMT =
            "Telegram 侧车地址无效（%s）：请填写 tg-user-bridge 的 HTTP 地址（如 http://127.0.0.1:8081 或 http://tg-user-bridge:8081），无需填写 Telegram 官方 DC IP（如 149.154.167.50:443）";
    /** Telegram 侧车服务不可达提示模板 */
    public static final String TELEGRAM_BRIDGE_UNREACHABLE_FMT =
            "无法连接 Telegram 侧车服务 tg-user-bridge（%s），请确认侧车已启动（docker compose up -d 或在 tg-user-bridge 目录执行 go run .）且 MUSE_TELEGRAM_BRIDGE_URL 配置正确";
    /** Telegram 侧车服务请求超时提示模板 */
    public static final String TELEGRAM_BRIDGE_TIMEOUT_FMT =
            "连接 Telegram 侧车服务超时（%s）：%s";

    // =========================================================================
    // 6. SSH / SFTP 中转异常消息
    // =========================================================================

    /** SSH 命令必填 */
    public static final String SSH_COMMAND_REQUIRED = "Command is required";
    /** SFTP 远程路径必填 */
    public static final String SSH_REMOTE_PATH_REQUIRED = "remotePath is required";
    /** SFTP 读取失败前缀 */
    public static final String SSH_SFTP_READ_FAILED_PREFIX = "SFTP read failed: ";
    /** SFTP 写入失败前缀 */
    public static final String SSH_SFTP_WRITE_FAILED_PREFIX = "SFTP write failed: ";
    /** SSH 命令执行超时模板 */
    public static final String SSH_COMMAND_TIMEOUT_FMT = "SSH command timed out after %dms";
    /** SSH 命令非零退出码前缀 */
    public static final String SSH_COMMAND_EXIT_PREFIX = "SSH command exited with code ";
    /** SSH 执行异常失败前缀 */
    public static final String SSH_EXEC_FAILED_PREFIX = "SSH exec failed: ";
    /** SSH 私钥缺失 */
    public static final String SSH_PRIVATE_KEY_MISSING = "SSH privateKey is missing";
    /** 开启严格主机密钥校验时缺少 knownHosts 主机公钥 */
    public static final String SSH_KNOWN_HOSTS_REQUIRED =
            "已启用 SSH 主机密钥严格校验（strictHostKeyChecking=true），必须配置 knownHosts 目标主机公钥（可通过 ssh-keyscan -p <端口> <主机> 获取）";
    /** SSH knownHosts 内容格式无效提示前缀 */
    public static final String SSH_KNOWN_HOSTS_INVALID_PREFIX =
            "SSH knownHosts 格式无效，未能解析出合法主机公钥（示例：10.0.0.5 ssh-ed25519 AAAA...）: ";
    /** SSH 命令白名单未配置（保存/导入阶段强制必填） */
    public static final String SSH_ALLOWLIST_REQUIRED_CONFIG =
            "SSH 连接器必须配置 allowedCommandPrefixes（允许执行的命令前缀白名单，例如 ls,df,uname,uptime），默认禁止任意命令执行";
    /** SSH 命令白名单包含非法字符或通配符提示模板 */
    public static final String SSH_ALLOWLIST_PREFIX_INVALID_FMT =
            "SSH 命令白名单包含非法条目（%s）：不允许通配符或 Shell 元字符";
    /** SSH 命令白名单包含高危解释器或提权命令提示模板 */
    public static final String SSH_ALLOWLIST_EXECUTABLE_FORBIDDEN_FMT =
            "SSH 命令白名单禁止配置高危 Shell/解释器/提权命令（%s），请仅放行最小必要运维指令";
    /** SSH 运行时未配置命令白名单默认拒绝（Fail-Closed） */
    public static final String SSH_ALLOWLIST_REQUIRED_RUNTIME =
            "SSH exec blocked: allowedCommandPrefixes is not configured (default-deny policy)";
    /** 禁止 Shell 链式、后台、重定向与控制字符 */
    public static final String SSH_CHAINING_BLOCKED =
            "Shell chaining, redirection, variable expansion, or control characters are blocked";
    /** 命令不在白名单允许前缀范围内 */
    public static final String SSH_COMMAND_NOT_ALLOWED = "Command not allowed by allowedCommandPrefixes policy";
    /** SFTP 目录白名单格式或路径非法提示模板 */
    public static final String SSH_SFTP_ROOT_INVALID_FMT =
            "SSH SFTP 目录白名单配置非法（%s）：必须为规范化绝对路径，禁止 '/'、'..'、'~'、敏感目录或系统关键目录";
    /** 开启 SFTP 写入前必须先配置 allowedSftpRoots */
    public static final String SSH_SFTP_WRITE_REQUIRES_ROOTS =
            "启用 SFTP 写入权限（allowSftpWrite=true）前，必须先配置 allowedSftpRoots 绝对目录白名单";
    /** 未配置 SFTP 目录白名单时默认禁止 SFTP 读写 */
    public static final String SSH_SFTP_DISABLED_NO_ROOTS =
            "SFTP access is disabled: configure allowedSftpRoots on this SSH connector first";
    /** 未开启 SFTP 写入权限时禁止写入 */
    public static final String SSH_SFTP_WRITE_DISABLED =
            "SFTP write is disabled by default on this SSH connector (allowSftpWrite=false)";
    /** SFTP 目标路径越界或命中敏感路径拦截提示前缀 */
    public static final String SSH_SFTP_PATH_NOT_ALLOWED_PREFIX =
            "SFTP remotePath is outside allowedSftpRoots or targets a protected path: ";
}
