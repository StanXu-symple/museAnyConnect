package com.muse.connect.security;

import com.muse.connect.config.AppProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.TelegramRelayConstants;
import com.muse.connect.constant.XRelayConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.service.ConnectorException;
import com.muse.connect.service.OAuth1Signer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 出站目标安全策略守卫（应用层第一道防线）。
 * <p>
 * 强制约束：
 * 1) X / Telegram Bot 连接器**仅支持 HTTPS 官方域名**（{@code https://api.x.com}、{@code https://x.com}、
 *    {@code https://abs.twimg.com}、{@code https://api.telegram.org}），禁止任何自定义第三方 API Base URL；
 * 2) Telegram 个人号侧车（{@code tg-user-bridge}）**仅支持本机 {@code 127.0.0.1} 钉死服务端配置端口与固定 {@code /bridge/*} 路径白名单**，
 *    禁止任何前端表单或逐请求 {@code bridgeUrl} 覆盖；
 * 3) 对 X 通用转发强制限制 HTTP 方法白名单与路径字符安全，并对出站代理主机拦截云元数据地址。
 */
@Component
public class OutboundTargetPolicy {

    private static final Set<String> OFFICIAL_X_ASSET_HOSTS = Set.of(
            XRelayConstants.HOST_WEB_X,
            XRelayConstants.HOST_ABS_TWIMG
    );

    private final AppProperties appProperties;

    /**
     * 仅限单元测试/集成测试通过编程方式挂载的本地 127.0.0.1 MockServer 覆盖地址（不暴露任何环境变量或配置入口）。
     */
    private volatile URI testLoopbackBaseUri;

    /**
     * 仅限单元测试/集成测试通过编程方式挂载的本地 127.0.0.1 侧车模拟端口（生产恒为 null，严格钉死 8081）。
     */
    private volatile Integer testBridgeLoopbackPort;

    public OutboundTargetPolicy(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    /** 仅测试使用：允许将 X / Telegram Bot 官方端点临时指向本机 127.0.0.1 MockServer；传 null 立即恢复 */
    public void setTestLoopbackBaseUri(URI mockBaseUri) {
        if (mockBaseUri == null) {
            this.testLoopbackBaseUri = null;
            return;
        }
        if (!HttpConstants.SCHEME_HTTP.equalsIgnoreCase(mockBaseUri.getScheme())
                || !TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(mockBaseUri.getHost())
                || mockBaseUri.getPort() <= 0) {
            throw new IllegalArgumentException("Test loopback override only accepts http://127.0.0.1:<port>");
        }
        this.testLoopbackBaseUri = URI.create(
                HttpConstants.SCHEME_HTTP + "://" + TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST + ":" + mockBaseUri.getPort()
        );
    }

    /** 仅测试使用：允许将本机侧车钉死端口临时指向随机测试端口；传 null 立即恢复为 8081 */
    public void setTestBridgeLoopbackPort(Integer mockPort) {
        if (mockPort == null) {
            this.testBridgeLoopbackPort = null;
            return;
        }
        if (mockPort < 1 || mockPort > 65535) {
            throw new IllegalArgumentException("Test bridge port must be in 1..65535");
        }
        this.testBridgeLoopbackPort = mockPort;
    }

    /** 返回当前生效的侧车钉死端口（生产恒为 8081） */
    public int getPinnedBridgePort() {
        Integer testPort = testBridgeLoopbackPort;
        return testPort != null ? testPort : TelegramRelayConstants.BRIDGE_PINNED_PORT;
    }

    public boolean isTestLoopbackActive() {
        return testLoopbackBaseUri != null;
    }

    /**
     * 保存/导入连接器前校验网络配置：禁止填写自定义非官方 API Base URL 与连接器级自定义代理。
     */
    public void validateConnectorConfig(ConnectorType type, AuthMode authMode, ConnectorConfig cfg) {
        if (cfg == null) {
            return;
        }
        if (type == ConnectorType.X || type == ConnectorType.TELEGRAM) {
            validateConfiguredBaseUrl(type, authMode, cfg.getApiBaseUrl());
            rejectConnectorOrRequestProxy(cfg.getProxyHost(), cfg.getProxyPort());
        }
        if (type == ConnectorType.TELEGRAM && authMode == AuthMode.BOT_TOKEN) {
            validateConfiguredBotMethods(cfg.getAllowedBotMethods());
        }
    }

    /** 禁止通过连接器表单/API 或交互登录请求体传入自定义 proxyHost / proxyPort（防止借代理探测内网或绕过 SafeDnsResolver） */
    public void rejectConnectorOrRequestProxy(String proxyHost, Integer proxyPort) {
        if (StringUtils.hasText(proxyHost) || (proxyPort != null && proxyPort > 0)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_CONNECTOR_PROXY_FORBIDDEN
            );
        }
    }

    /**
     * 解析并校验运维通过环境变量配置的静态出站 HTTP 代理（{@code muse.relay.outbound-proxy-url}）。
     * 留空表示直连（强制走 {@link SafeDnsResolver.Mode#PUBLIC_OFFICIAL}）；
     * 非空时必须为合法 {@code http://<host>:<port>} 且严禁指向云元数据或链路本地地址。
     */
    public Optional<ServerProxy> resolveServerHttpProxy() {
        String raw = appProperties.getOutboundProxyUrl();
        if (!StringUtils.hasText(raw)) {
            return Optional.empty();
        }
        String trimmed = raw.trim().replaceAll(HttpConstants.TRAILING_SLASH_REGEX, RouteConstants.EMPTY);
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_SERVER_PROXY_INVALID_FMT.formatted(raw)
            );
        }
        boolean validScheme = HttpConstants.SCHEME_HTTP.equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort();
        boolean validPort = port >= 1 && port <= 65535;
        boolean emptyPath = !StringUtils.hasText(uri.getRawPath()) || RouteConstants.ROOT.equals(uri.getRawPath());
        if (!validScheme
                || !StringUtils.hasText(host)
                || !validPort
                || !emptyPath
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || SafeIpValidator.isCloudMetadataHostname(host)
                || SafeIpValidator.isNumericCloudMetadataLiteral(host)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_SERVER_PROXY_INVALID_FMT.formatted(raw)
            );
        }
        return Optional.of(new ServerProxy(host, port));
    }

    /** 校验并解析 X 官方基础地址（生产恒为 https://api.x.com 或 https://x.com） */
    public URI resolveXBaseUri(AuthMode authMode) {
        if (testLoopbackBaseUri != null) {
            return testLoopbackBaseUri;
        }
        String official = (authMode == AuthMode.COOKIE_AUTH)
                ? XRelayConstants.DEFAULT_WEB_BASE_URL
                : XRelayConstants.DEFAULT_BASE_URL;
        return URI.create(official);
    }

    /** 校验并解析 X 官方媒体上传基础地址（COOKIE_AUTH / OAUTH1A 恒为 https://upload.x.com，BEARER_TOKEN 恒为 https://api.x.com） */
    public URI resolveXUploadBaseUri(AuthMode authMode) {
        if (testLoopbackBaseUri != null) {
            return testLoopbackBaseUri;
        }
        String official = (authMode == AuthMode.BEARER_TOKEN)
                ? XRelayConstants.DEFAULT_BASE_URL
                : XRelayConstants.DEFAULT_UPLOAD_BASE_URL;
        return URI.create(official);
    }

    /** 校验 HTTP 方法与路径并安全拼装 X 媒体上传请求 URI（严格锁死官方上传端点） */
    public XTargetUris buildXUploadUris(
            AuthMode authMode,
            String method,
            String rawPath,
            Map<String, String> queryParams
    ) {
        return buildXRequestUrisForBase(resolveXUploadBaseUri(authMode), method, rawPath, queryParams);
    }

    /** 校验 HTTP 方法与路径并安全拼装 X 请求 URI（保证最终 scheme/host/port 与官方端点严格一致） */
    public XTargetUris buildXRequestUris(
            AuthMode authMode,
            String method,
            String rawPath,
            Map<String, String> queryParams
    ) {
        return buildXRequestUrisForBase(resolveXBaseUri(authMode), method, rawPath, queryParams);
    }

    private XTargetUris buildXRequestUrisForBase(
            URI officialBase,
            String method,
            String rawPath,
            Map<String, String> queryParams
    ) {
        String httpMethod = StringUtils.hasText(method)
                ? method.trim().toUpperCase(Locale.ROOT)
                : HttpConstants.METHOD_GET;
        if (!HttpConstants.ALLOWED_RELAY_METHODS.contains(httpMethod)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_HTTP_METHOD_NOT_ALLOWED_PREFIX + httpMethod
            );
        }

        String normalizedPath = validateAndNormalizePath(rawPath);
        URI baseUri;
        URI fullUri;
        try {
            baseUri = URI.create(officialBase + normalizedPath);
            fullUri = appendQueryParams(baseUri, queryParams);
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_INVALID_PATH_PREFIX + rawPath
            );
        }

        if (!sameOrigin(officialBase, baseUri) || !sameOrigin(officialBase, fullUri)
                || fullUri.getRawUserInfo() != null) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_INVALID_PATH_PREFIX + rawPath
            );
        }
        return new XTargetUris(httpMethod, normalizedPath, baseUri, fullUri);
    }

    /** 校验 X 网页端（COOKIE_AUTH）引导页或静态 JS 脚本 URL，仅允许 https://x.com 与 https://abs.twimg.com */
    public URI validateXWebOrAssetUri(URI uri) {
        if (uri == null || uri.getRawUserInfo() != null || !StringUtils.hasText(uri.getHost())) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + uri
            );
        }
        if (testLoopbackBaseUri != null && sameOrigin(testLoopbackBaseUri, uri)) {
            return uri;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        boolean validPort = (port == -1 || port == 443);
        if (!SecurityConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme)
                || !validPort
                || !OFFICIAL_X_ASSET_HOSTS.contains(host)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + uri
            );
        }
        return uri;
    }

    /**
     * 校验 Telegram Bot API 方法是否符合全局安全业务白名单与当前连接器可选子集白名单（默认拒绝管理/Webhook/生命周期方法）。
     */
    public String validateTelegramBotMethod(ConnectorConfig cfg, String method, boolean enforceProfileMethods) {
        if (!StringUtils.hasText(method) || !method.trim().matches(TelegramRelayConstants.METHOD_NAME_REGEX)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_INVALID_METHOD_NAME);
        }
        String trimmed = method.trim();
        // 第一层：全局安全业务方法白名单（硬上限，精确大小写匹配，彻底拦截 setWebhook / logOut 等）
        if (!TelegramRelayConstants.ALLOWED_BOT_METHODS.contains(trimmed)) {
            throw new ConnectorException(
                    HttpStatus.FORBIDDEN,
                    ExceptionMessageConstants.TELEGRAM_METHOD_NOT_ALLOWED_FMT.formatted(trimmed)
            );
        }
        // 第二层：Profile 级可收缩子集白名单（若配置则取与全局白名单的交集，绝不允许突破全局上限）
        if (enforceProfileMethods && cfg != null && StringUtils.hasText(cfg.getAllowedBotMethods())) {
            Set<String> profileAllowed = parseProfileAllowedBotMethods(cfg.getAllowedBotMethods());
            if (!profileAllowed.contains(trimmed)) {
                throw new ConnectorException(
                        HttpStatus.FORBIDDEN,
                        ExceptionMessageConstants.TELEGRAM_METHOD_NOT_ALLOWED_FMT.formatted(trimmed)
                );
            }
        }
        return trimmed;
    }

    /** 校验并拼装 Telegram 官方 Bot API URI（生产恒为 https://api.telegram.org/bot<token>/<method>） */
    public URI buildTelegramBotUri(String botToken, String method) {
        String safeMethod = validateTelegramBotMethod(null, method, false);
        if (!StringUtils.hasText(botToken)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_BOT_TOKEN_MISSING);
        }
        String cleanToken = botToken.trim();
        for (int i = 0; i < cleanToken.length(); i++) {
            char c = cleanToken.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '/' || c == '\\' || c == '?' || c == '#' || c == '@') {
                throw new ConnectorException(
                        HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + safeMethod
                );
            }
        }
        URI officialBase = testLoopbackBaseUri != null
                ? testLoopbackBaseUri
                : URI.create(TelegramRelayConstants.DEFAULT_BASE_URL);
        URI target;
        try {
            target = URI.create(
                    officialBase + TelegramRelayConstants.BOT_PATH_PREFIX + cleanToken + HttpConstants.SLASH + safeMethod
            );
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + safeMethod
            );
        }
        if (!sameOrigin(officialBase, target) || target.getRawUserInfo() != null) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + safeMethod
            );
        }
        return target;
    }

    /**
     * 校验并拼装本机 Telegram 侧车 URI：
     * 1) 严格禁止任何表单或逐请求 {@code overrideBridgeUrl} 覆盖；
     * 2) 严格钉死本机 {@code http://127.0.0.1:8081}（不允许任意端口 1-65535，防止探测本机 Redis/Docker/管理端口）；
     * 3) 严格钉死路径白名单（{@link TelegramRelayConstants#ALLOWED_BRIDGE_PATHS}）。
     */
    public URI resolvePinnedBridgeUri(String bridgePath, String overrideBridgeUrl) {
        if (StringUtils.hasText(overrideBridgeUrl)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_BRIDGE_OVERRIDE_FORBIDDEN
            );
        }
        if (!StringUtils.hasText(bridgePath) || !TelegramRelayConstants.ALLOWED_BRIDGE_PATHS.contains(bridgePath)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_BRIDGE_PATH_FORBIDDEN_PREFIX + bridgePath
            );
        }

        Integer testPort = testBridgeLoopbackPort;
        if (testPort != null) {
            return URI.create(
                    HttpConstants.SCHEME_HTTP + HttpConstants.SCHEME_SEPARATOR
                            + TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST
                            + HttpConstants.COLON + testPort + bridgePath
            );
        }

        URI pinnedBase = parseAndValidatePinnedBridgeBase(appProperties.getTelegramBridgeUrl());
        return URI.create(pinnedBase + bridgePath);
    }

    /** 解析并校验服务端配置的侧车地址，必须精确为 http://127.0.0.1:8081（不允许更改端口、主机、路径或查询参数） */
    public URI parseAndValidatePinnedBridgeBase(String rawConfigUrl) {
        String raw = StringUtils.hasText(rawConfigUrl)
                ? rawConfigUrl.trim()
                : TelegramRelayConstants.DEFAULT_BRIDGE_URL;
        String normalized = raw.replaceAll(HttpConstants.TRAILING_SLASH_REGEX, RouteConstants.EMPTY);
        URI uri;
        try {
            uri = URI.create(normalized);
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_BRIDGE_CONFIG_INVALID_FMT.formatted(raw)
            );
        }
        boolean validScheme = HttpConstants.SCHEME_HTTP.equalsIgnoreCase(uri.getScheme());
        boolean pinnedHost = TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(uri.getHost());
        boolean pinnedPort = uri.getPort() == TelegramRelayConstants.BRIDGE_PINNED_PORT;
        boolean emptyPath = !StringUtils.hasText(uri.getRawPath()) || RouteConstants.ROOT.equals(uri.getRawPath());
        if (!validScheme || !pinnedHost || !pinnedPort || !emptyPath
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_BRIDGE_CONFIG_INVALID_FMT.formatted(raw)
            );
        }
        return URI.create(TelegramRelayConstants.DEFAULT_BRIDGE_URL);
    }

    /**
     * 传输层二次兜底校验：在 {@link com.muse.connect.config.HttpClientFactory#executeBridge} 发包前，
     * 强制验证最终 URI 的协议、主机（127.0.0.1）、固定端口（生产恒为 8081）与 /bridge/* 白名单路径。
     */
    public void assertPinnedBridgeUri(URI uri) throws IOException {
        if (uri == null
                || !HttpConstants.SCHEME_HTTP.equalsIgnoreCase(uri.getScheme())
                || !TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(uri.getHost())
                || uri.getPort() != getPinnedBridgePort()
                || !TelegramRelayConstants.ALLOWED_BRIDGE_PATHS.contains(uri.getRawPath())
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IOException(ExceptionMessageConstants.OUTBOUND_BRIDGE_URI_NOT_PINNED_PREFIX + uri);
        }
    }

    private void validateConfiguredBotMethods(String rawMethods) {
        if (!StringUtils.hasText(rawMethods)) {
            return;
        }
        String[] entries = rawMethods.split(TelegramRelayConstants.BOT_METHOD_DELIMITER);
        int validCount = 0;
        for (String rawEntry : entries) {
            String trimmed = rawEntry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!TelegramRelayConstants.ALLOWED_BOT_METHODS.contains(trimmed)) {
                throw new ConnectorException(
                        HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.TELEGRAM_ALLOWED_METHODS_CONFIG_INVALID_FMT.formatted(trimmed)
                );
            }
            validCount++;
        }
        if (validCount == 0) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.TELEGRAM_ALLOWED_METHODS_CONFIG_INVALID_FMT.formatted(rawMethods)
            );
        }
    }

    private Set<String> parseProfileAllowedBotMethods(String rawMethods) {
        Set<String> allowed = new HashSet<>();
        for (String rawEntry : rawMethods.split(TelegramRelayConstants.BOT_METHOD_DELIMITER)) {
            String trimmed = rawEntry.trim();
            // 运行时取与全局安全白名单的交集，确保历史库脏数据也无法突破全局上限
            if (!trimmed.isEmpty() && TelegramRelayConstants.ALLOWED_BOT_METHODS.contains(trimmed)) {
                allowed.add(trimmed);
            }
        }
        return allowed;
    }

    private void validateConfiguredBaseUrl(ConnectorType type, AuthMode authMode, String configuredBaseUrl) {
        if (!StringUtils.hasText(configuredBaseUrl)) {
            return;
        }
        String normalized = configuredBaseUrl.trim().replaceAll(HttpConstants.TRAILING_SLASH_REGEX, RouteConstants.EMPTY);
        if (type == ConnectorType.TELEGRAM && authMode == AuthMode.USER_SESSION) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_BRIDGE_OVERRIDE_FORBIDDEN
            );
        }
        String expectedOfficial = resolveOfficialDisplayUrl(type, authMode);
        if (!expectedOfficial.equalsIgnoreCase(normalized)) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_CUSTOM_BASE_URL_FORBIDDEN_FMT.formatted(normalized, expectedOfficial)
            );
        }
    }

    private String resolveOfficialDisplayUrl(ConnectorType type, AuthMode authMode) {
        if (type == ConnectorType.TELEGRAM) {
            return TelegramRelayConstants.DEFAULT_BASE_URL;
        }
        return authMode == AuthMode.COOKIE_AUTH
                ? XRelayConstants.DEFAULT_WEB_BASE_URL
                : XRelayConstants.DEFAULT_BASE_URL;
    }

    private String validateAndNormalizePath(String rawPath) {
        if (!StringUtils.hasText(rawPath)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_API_PATH_REQUIRED);
        }
        String trimmed = rawPath.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '\\' || c == '#') {
                throw new ConnectorException(
                        HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.OUTBOUND_INVALID_PATH_PREFIX + rawPath
                );
            }
        }
        String normalized = trimmed.startsWith(HttpConstants.SLASH) ? trimmed : (HttpConstants.SLASH + trimmed);
        if (normalized.startsWith(RouteConstants.UNSAFE_REDIRECT_DOUBLE_SLASH)
                || normalized.contains("..")
                || normalized.contains("@")) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.OUTBOUND_INVALID_PATH_PREFIX + rawPath
            );
        }
        return normalized;
    }

    private URI appendQueryParams(URI baseUri, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return baseUri;
        }
        String query = queryParams.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null)
                .map(e -> OAuth1Signer.percentEncode(e.getKey()) + HttpConstants.EQUALS + OAuth1Signer.percentEncode(e.getValue()))
                .collect(Collectors.joining(RouteConstants.QUERY_AMP));
        if (query.isEmpty()) {
            return baseUri;
        }
        String sep = baseUri.getRawQuery() == null ? RouteConstants.QUERY_PREFIX : RouteConstants.QUERY_AMP;
        return URI.create(baseUri + sep + query);
    }

    private boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.getScheme() == null || b.getScheme() == null || a.getHost() == null || b.getHost() == null) {
            return false;
        }
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private int effectivePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return SecurityConstants.SCHEME_HTTPS.equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** 校验通过后的 X 请求目标元数据 */
    public record XTargetUris(String httpMethod, String normalizedPath, URI baseUri, URI fullUri) {}

    /** 服务端静态出站 HTTP 代理目标（仅来自运维环境变量 MUSE_OUTBOUND_PROXY_URL） */
    public record ServerProxy(String host, int port) {}
}
