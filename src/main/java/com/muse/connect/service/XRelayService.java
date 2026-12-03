package com.muse.connect.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muse.connect.config.AppProperties;
import com.muse.connect.config.HttpClientFactory;
import com.muse.connect.config.HttpClientFactory.OutboundHttpResponse;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.XRelayConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.OutboundTargetPolicy;
import com.muse.connect.security.OutboundTargetPolicy.XTargetUris;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

@Service
public class XRelayService {

    private static final Logger log = LoggerFactory.getLogger(XRelayService.class);

    public static final String DEFAULT_BASE_URL = XRelayConstants.DEFAULT_BASE_URL;
    public static final String DEFAULT_WEB_BASE_URL = XRelayConstants.DEFAULT_WEB_BASE_URL;

    /** 官方 X 网页客户端内置的公共 Bearer Token（与 auth_token + ct0 配合使用）。 */
    public static final String DEFAULT_WEB_BEARER_TOKEN = XRelayConstants.DEFAULT_WEB_BEARER_TOKEN;

    private static final String DEFAULT_USER_AGENT = XClientTransactionIdProvider.DEFAULT_WEB_USER_AGENT;

    private static final Map<String, String> DEFAULT_GRAPHQL_QUERY_IDS = XRelayConstants.DEFAULT_GRAPHQL_QUERY_IDS;

    private final ConnectorService connectorService;
    private final HttpClientFactory httpClientFactory;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final RelayActivityBuffer activityBuffer;
    private final XClientTransactionIdProvider transactionIdProvider;
    private final OutboundTargetPolicy targetPolicy;

    public XRelayService(
            ConnectorService connectorService,
            HttpClientFactory httpClientFactory,
            AppProperties properties,
            ObjectMapper objectMapper,
            RelayActivityBuffer activityBuffer,
            XClientTransactionIdProvider transactionIdProvider,
            OutboundTargetPolicy targetPolicy
    ) {
        this.connectorService = connectorService;
        this.httpClientFactory = httpClientFactory;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.activityBuffer = activityBuffer;
        this.transactionIdProvider = transactionIdProvider;
        this.targetPolicy = targetPolicy;
    }

    public RelayResponse relay(
            String profileId,
            String method,
            String path,
            Map<String, String> queryParams,
            Object body
    ) {
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.X);
        return execute(profile, method, path, queryParams, body);
    }

    /** 待上传的 X 媒体图片输入（可由 Base64 解码或 multipart 文件构造） */
    public record MediaUploadInput(byte[] bytes, String declaredMediaType, String altText) {
    }

    /** 校验并归一化后的图片媒体对象 */
    private record ValidatedMedia(
            byte[] bytes,
            String mediaType,
            String mediaCategory,
            String fileName,
            String altText
    ) {
    }

    /** 将 Base64 字符串（兼容 data:image/...;base64,... 前缀）解析为 {@link MediaUploadInput} */
    public MediaUploadInput parseBase64Media(String dataBase64, String declaredMediaType, String altText) {
        if (!StringUtils.hasText(dataBase64)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
        }
        String raw = dataBase64.trim();
        if (raw.length() > XRelayConstants.MAX_BASE64_CHARS) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.X_MEDIA_TOO_LARGE_FMT.formatted(
                            XRelayConstants.MAX_GIF_BYTES, HttpConstants.MIME_IMAGE_GIF
                    )
            );
        }
        String effectiveDeclared = declaredMediaType;
        String base64Body = raw;
        if (raw.regionMatches(true, 0, XRelayConstants.DATA_URI_PREFIX, 0, XRelayConstants.DATA_URI_PREFIX.length())) {
            int markerIdx = raw.toLowerCase(Locale.ROOT).indexOf(XRelayConstants.DATA_URI_BASE64_MARKER);
            if (markerIdx < 0) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_INVALID_BASE64);
            }
            String uriMime = raw.substring(XRelayConstants.DATA_URI_PREFIX.length(), markerIdx).trim();
            if (!StringUtils.hasText(effectiveDeclared) && StringUtils.hasText(uriMime)) {
                effectiveDeclared = uriMime;
            }
            base64Body = raw.substring(markerIdx + XRelayConstants.DATA_URI_BASE64_MARKER.length());
        }
        String compact = base64Body.replaceAll(XRelayConstants.WHITESPACE_REGEX, RouteConstants.EMPTY);
        if (!StringUtils.hasText(compact)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(compact);
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_INVALID_BASE64);
        }
        return new MediaUploadInput(decoded, effectiveDeclared, altText);
    }

    /** 上传单张 Base64 图片到 X 并返回 mediaId */
    public RelayResponse uploadMediaBase64(String profileId, String dataBase64, String mediaType, String altText) {
        return uploadMedia(profileId, parseBase64Media(dataBase64, mediaType, altText));
    }

    /** 上传单张二进制图片到 X 并返回 mediaId（自动适配 COOKIE_AUTH、OAUTH1A 与 BEARER_TOKEN） */
    public RelayResponse uploadMedia(String profileId, MediaUploadInput input) {
        ValidatedMedia media = validateAndPrepareMedia(input);
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.X);
        return executeMediaUpload(profile, media);
    }

    public RelayResponse postTweet(String profileId, String text, String replyToTweetId) {
        return postTweet(profileId, text, replyToTweetId, null, null);
    }

    /**
     * 发送推文或回复，支持纯文本、已有 mediaIds、以及内联图片（自动上传后一并附带发帖）。
     */
    public RelayResponse postTweet(
            String profileId,
            String text,
            String replyToTweetId,
            List<String> mediaIds,
            List<MediaUploadInput> inlineMedia
    ) {
        List<String> validatedMediaIds = normalizeAndValidateMediaIds(mediaIds);
        List<ValidatedMedia> validatedInline = new ArrayList<>();
        if (inlineMedia != null) {
            for (MediaUploadInput item : inlineMedia) {
                validatedInline.add(validateAndPrepareMedia(item));
            }
        }

        int totalMediaCount = validatedMediaIds.size() + validatedInline.size();
        if (totalMediaCount > XRelayConstants.MAX_MEDIA_PER_TWEET) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_COUNT_EXCEEDED);
        }
        boolean hasGif = validatedInline.stream()
                .anyMatch(m -> HttpConstants.MIME_IMAGE_GIF.equals(m.mediaType()));
        if (hasGif && totalMediaCount > 1) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_GIF_MIX_FORBIDDEN);
        }
        if (!StringUtils.hasText(text) && totalMediaCount == 0) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_TWEET_TEXT_REQUIRED);
        }

        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.X);

        // 先按顺序完成全部内联图片上传；任意一张失败则立即中止，避免发出缺图推文
        List<String> allMediaIds = new ArrayList<>(validatedMediaIds);
        for (ValidatedMedia item : validatedInline) {
            RelayResponse uploadResp = executeMediaUpload(profile, item);
            if (!uploadResp.success()) {
                return uploadResp;
            }
            String uploadedId = extractUploadedMediaId(uploadResp.data());
            if (!StringUtils.hasText(uploadedId)) {
                return RelayResponse.fail(
                        profile.getId(), ConnectorType.X, 502, uploadResp.durationMs(),
                        ExceptionMessageConstants.X_MEDIA_UPLOAD_NO_ID, uploadResp.data()
                );
            }
            allMediaIds.add(uploadedId);
        }

        String effectiveText = text != null ? text : RouteConstants.EMPTY;
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
            return postTweetViaCookie(profile, effectiveText, replyToTweetId, allMediaIds);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (StringUtils.hasText(effectiveText)) {
            payload.put(XRelayConstants.FIELD_TEXT, effectiveText);
        }
        if (!allMediaIds.isEmpty()) {
            payload.put(XRelayConstants.FIELD_MEDIA, Map.of(XRelayConstants.FIELD_MEDIA_IDS, allMediaIds));
        }
        if (StringUtils.hasText(replyToTweetId)) {
            payload.put(
                    XRelayConstants.FIELD_REPLY,
                    Map.of(XRelayConstants.FIELD_IN_REPLY_TO_TWEET_ID, replyToTweetId.trim())
            );
        }
        return execute(profile, HttpConstants.METHOD_POST, XRelayConstants.PATH_V2_TWEETS, null, payload);
    }

    public RelayResponse searchRecent(String profileId, String query, int maxResults) {
        if (!StringUtils.hasText(query)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_SEARCH_QUERY_REQUIRED);
        }
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.X);
        int bounded = Math.max(10, Math.min(maxResults, 100));
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
            return searchViaCookie(profile, query, bounded);
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put(XRelayConstants.PARAM_QUERY, query);
        params.put(XRelayConstants.PARAM_MAX_RESULTS, String.valueOf(bounded));
        return execute(profile, HttpConstants.METHOD_GET, XRelayConstants.PATH_V2_SEARCH_RECENT, params, null);
    }

    public RelayResponse getUserByUsername(String profileId, String username) {
        if (!StringUtils.hasText(username)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_USERNAME_REQUIRED);
        }
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.X);
        String clean = username.trim().replaceFirst(XRelayConstants.LEADING_AT_REGEX, RouteConstants.EMPTY);
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
            return getUserViaCookie(profile, clean);
        }
        return execute(
                profile,
                HttpConstants.METHOD_GET,
                XRelayConstants.PATH_V2_USER_BY_USERNAME_PREFIX + OAuth1Signer.percentEncode(clean),
                null,
                null
        );
    }

    public RelayResponse test(ConnectorProfile profile) {
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
            RelayResponse response = execute(profile, HttpConstants.METHOD_GET, XRelayConstants.PATH_WEB_ACCOUNT_SETTINGS, null, null);
            if (!response.success() && (response.statusCode() == 403 || response.statusCode() == 404)) {
                return execute(
                        profile,
                        HttpConstants.METHOD_GET,
                        XRelayConstants.PATH_WEB_VERIFY_CREDENTIALS,
                        Map.of(XRelayConstants.PARAM_SKIP_STATUS, XRelayConstants.VALUE_TRUE),
                        null
                );
            }
            return response;
        }
        RelayResponse response = execute(profile, HttpConstants.METHOD_GET, XRelayConstants.PATH_V2_USERS_ME, null, null);
        if (!response.success() && response.statusCode() == 403 && profile.getAuthMode() == AuthMode.BEARER_TOKEN) {
            return execute(profile, HttpConstants.METHOD_GET, XRelayConstants.PATH_V2_PUBLIC_TEST_USER, null, null);
        }
        return response;
    }

    private RelayResponse postTweetViaCookie(
            ConnectorProfile profile,
            String text,
            String replyToTweetId,
            List<String> mediaIds
    ) {
        return executeGraphqlOperation(profile, XRelayConstants.OP_CREATE_TWEET, op -> {
            List<Map<String, Object>> mediaEntities = new ArrayList<>();
            if (mediaIds != null) {
                for (String mediaId : mediaIds) {
                    Map<String, Object> entity = new LinkedHashMap<>();
                    entity.put(XRelayConstants.FIELD_MEDIA_ID, mediaId);
                    entity.put(XRelayConstants.FIELD_TAGGED_USERS, List.of());
                    mediaEntities.add(entity);
                }
            }
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put(XRelayConstants.FIELD_TWEET_TEXT, text);
            variables.put(XRelayConstants.FIELD_DARK_REQUEST, false);
            variables.put(
                    XRelayConstants.FIELD_MEDIA,
                    Map.of(
                            XRelayConstants.FIELD_MEDIA_ENTITIES, mediaEntities,
                            XRelayConstants.FIELD_POSSIBLY_SENSITIVE, false
                    )
            );
            variables.put(XRelayConstants.FIELD_SEMANTIC_ANNOTATION_IDS, List.of());
            if (StringUtils.hasText(replyToTweetId)) {
                variables.put(XRelayConstants.FIELD_REPLY, Map.of(
                        XRelayConstants.FIELD_IN_REPLY_TO_TWEET_ID, replyToTweetId.trim(),
                        XRelayConstants.FIELD_EXCLUDE_REPLY_USER_IDS, List.of()
                ));
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(XRelayConstants.PARAM_VARIABLES, variables);
            payload.put(XRelayConstants.PARAM_FEATURES, mergeFeatureSwitches(defaultTweetFeatures(), op.featureSwitches()));
            payload.put(XRelayConstants.FIELD_QUERY_ID, op.queryId());
            return execute(
                    profile,
                    HttpConstants.METHOD_POST,
                    XRelayConstants.PATH_WEB_GRAPHQL_PREFIX + op.queryId() + HttpConstants.SLASH + XRelayConstants.OP_CREATE_TWEET,
                    null,
                    payload,
                    false
            );
        });
    }

    private RelayResponse searchViaCookie(ConnectorProfile profile, String query, int count) {
        return executeGraphqlOperation(profile, XRelayConstants.OP_SEARCH_TIMELINE, op -> {
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put(XRelayConstants.FIELD_RAW_QUERY, query);
            variables.put(XRelayConstants.FIELD_COUNT, count);
            variables.put(XRelayConstants.FIELD_QUERY_SOURCE, XRelayConstants.VALUE_TYPED_QUERY);
            variables.put(XRelayConstants.FIELD_PRODUCT, XRelayConstants.VALUE_LATEST);

            Map<String, String> params = new LinkedHashMap<>();
            params.put(XRelayConstants.PARAM_VARIABLES, writeJson(variables));
            params.put(XRelayConstants.PARAM_FEATURES, writeJson(mergeFeatureSwitches(defaultTweetFeatures(), op.featureSwitches())));
            params.put(XRelayConstants.PARAM_FIELD_TOGGLES, writeJson(Map.of(XRelayConstants.FIELD_ARTICLE_RICH_CONTENT, false)));
            return execute(
                    profile,
                    HttpConstants.METHOD_GET,
                    XRelayConstants.PATH_WEB_GRAPHQL_PREFIX + op.queryId() + HttpConstants.SLASH + XRelayConstants.OP_SEARCH_TIMELINE,
                    params,
                    null,
                    false
            );
        });
    }

    private RelayResponse getUserViaCookie(ConnectorProfile profile, String screenName) {
        return executeGraphqlOperation(profile, XRelayConstants.OP_USER_BY_SCREEN_NAME, op -> {
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put(XRelayConstants.FIELD_SCREEN_NAME, screenName);
            variables.put(XRelayConstants.FIELD_SAFETY_MODE_USER_FIELDS, true);

            Map<String, String> params = new LinkedHashMap<>();
            params.put(XRelayConstants.PARAM_VARIABLES, writeJson(variables));
            params.put(XRelayConstants.PARAM_FEATURES, writeJson(mergeFeatureSwitches(defaultUserFeatures(), op.featureSwitches())));
            return execute(
                    profile,
                    HttpConstants.METHOD_GET,
                    XRelayConstants.PATH_WEB_GRAPHQL_PREFIX + op.queryId() + HttpConstants.SLASH + XRelayConstants.OP_USER_BY_SCREEN_NAME,
                    params,
                    null,
                    false
            );
        });
    }

    private RelayResponse executeGraphqlOperation(
            ConnectorProfile profile,
            String operationName,
            Function<XClientTransactionIdProvider.GraphqlOperationMeta, RelayResponse> invoker
    ) {
        ConnectorConfig cfg = profile.getConfig();
        String baseUrl = targetPolicy.resolveXBaseUri(profile.getAuthMode()).toString();
        int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, properties.getDefaultTimeoutMs());

        Optional<String> customQueryId = resolveCustomGraphqlQueryId(cfg, operationName);
        XClientTransactionIdProvider.GraphqlOperationMeta initialOp;
        if (customQueryId.isPresent()) {
            initialOp = new XClientTransactionIdProvider.GraphqlOperationMeta(customQueryId.get(), List.of());
        } else {
            initialOp = transactionIdProvider
                    .resolveGraphqlOperation(profile, baseUrl, operationName, timeoutMs, false)
                    .orElseGet(() -> new XClientTransactionIdProvider.GraphqlOperationMeta(
                            DEFAULT_GRAPHQL_QUERY_IDS.getOrDefault(operationName, operationName),
                            List.of()
                    ));
        }

        RelayResponse response = invoker.apply(initialOp);
        if (!response.success() && isCookieRefreshableStatus(response.statusCode())) {
            // 当 X 轮换 GraphQL queryId / featureSwitches 或事务签名密钥过期时，可能返回 403 或 404；
            // 此处一次性强制刷新网页签名密钥与前端脚本中的最新 GraphQL 元数据并自动重试一次。
            Optional<XClientTransactionIdProvider.GraphqlOperationMeta> refreshed = transactionIdProvider
                    .resolveGraphqlOperation(profile, baseUrl, operationName, timeoutMs, true);
            if (refreshed.isPresent()) {
                return invoker.apply(refreshed.get());
            }
            Optional<String> refreshedTidProbe = transactionIdProvider
                    .generateHeader(profile, baseUrl, HttpConstants.METHOD_POST, RouteConstants.ROOT, timeoutMs, false);
            if (refreshedTidProbe.isPresent()) {
                return invoker.apply(initialOp);
            }
        }
        return response;
    }

    private static boolean isCookieRefreshableStatus(int statusCode) {
        return statusCode == 403 || statusCode == 404;
    }

    private Map<String, Object> mergeFeatureSwitches(Map<String, Object> base, List<String> extraSwitches) {
        if (extraSwitches == null || extraSwitches.isEmpty()) {
            return base;
        }
        for (String sw : extraSwitches) {
            base.putIfAbsent(sw, false);
        }
        return base;
    }

    private RelayResponse execute(
            ConnectorProfile profile,
            String method,
            String path,
            Map<String, String> queryParams,
            Object body
    ) {
        return execute(profile, method, path, queryParams, body, true);
    }

    private RelayResponse execute(
            ConnectorProfile profile,
            String method,
            String path,
            Map<String, String> queryParams,
            Object body,
            boolean retryTidOnFailure
    ) {
        long start = System.currentTimeMillis();
        ConnectorConfig cfg = profile.getConfig();
        // 强制固定走官方 HTTPS 端点并校验方法/路径，彻底杜绝 SSRF 与自定义 Base URL 泄密
        XTargetUris targetUris = targetPolicy.buildXRequestUris(profile.getAuthMode(), method, path, queryParams);
        String httpMethod = targetUris.httpMethod();
        String normalizedPath = targetUris.normalizedPath();
        URI baseUri = targetUris.baseUri();
        URI fullUri = targetUris.fullUri();
        String baseUrl = targetPolicy.resolveXBaseUri(profile.getAuthMode()).toString();

        try {
            int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, properties.getDefaultTimeoutMs());
            String jsonBody = null;
            if (body != null
                    && !HttpConstants.METHOD_GET.equals(httpMethod)
                    && !HttpConstants.METHOD_DELETE.equals(httpMethod)) {
                jsonBody = (body instanceof String s) ? s : objectMapper.writeValueAsString(body);
            }

            String requestPath = StringUtils.hasText(baseUri.getPath()) ? baseUri.getPath() : RouteConstants.ROOT;
            String transactionId = null;
            if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
                transactionId = transactionIdProvider
                        .generateHeader(profile, baseUrl, httpMethod, requestPath, timeoutMs, false)
                        .orElse(null);
            }

            Map<String, String> headers = buildHeaders(baseUri, profile, httpMethod, queryParams, transactionId);
            OutboundHttpResponse resp = httpClientFactory.executePublic(
                    cfg, httpMethod, fullUri, headers, jsonBody,
                    jsonBody != null ? HttpConstants.MIME_APPLICATION_JSON : null,
                    timeoutMs
            );

            // 当 x-client-transaction-id 缺失或签名密钥过期时，X 网页接口可能返回 HTTP 403 或 404；
            // 在收到 403 / 404 时强制刷新事务签名密钥并重试一次。
            if (retryTidOnFailure
                    && profile.getAuthMode() == AuthMode.COOKIE_AUTH
                    && isCookieRefreshableStatus(resp.statusCode())) {
                String refreshedTid = transactionIdProvider
                        .generateHeader(profile, baseUrl, httpMethod, requestPath, timeoutMs, true)
                        .orElse(null);
                if (StringUtils.hasText(refreshedTid)) {
                    Map<String, String> retryHeaders = buildHeaders(baseUri, profile, httpMethod, queryParams, refreshedTid);
                    resp = httpClientFactory.executePublic(
                            cfg, httpMethod, fullUri, retryHeaders, jsonBody,
                            jsonBody != null ? HttpConstants.MIME_APPLICATION_JSON : null,
                            timeoutMs
                    );
                }
            }

            long durationMs = System.currentTimeMillis() - start;
            Object parsed = parseJsonOrText(resp.body());
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;

            activityBuffer.record(
                    profile.getId(), ConnectorType.X,
                    httpMethod + HttpConstants.SPACE + normalizedPath,
                    ok, resp.statusCode(), durationMs,
                    ok ? HttpConstants.SUMMARY_OK : (HttpConstants.SUMMARY_HTTP_PREFIX + resp.statusCode())
            );
            return ok
                    ? RelayResponse.ok(profile.getId(), ConnectorType.X, resp.statusCode(), durationMs, parsed)
                    : RelayResponse.fail(profile.getId(), ConnectorType.X, resp.statusCode(), durationMs,
                    ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + resp.statusCode(), parsed);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String action = httpMethod + HttpConstants.SPACE + normalizedPath;
            String safeReason = classifyTransportError(ex);
            log.warn(LogMessageConstants.X_RELAY_TRANSPORT_WARN, profile.getId(), action, ex.getMessage());
            activityBuffer.record(
                    profile.getId(), ConnectorType.X,
                    action,
                    false, 502, durationMs, safeReason
            );
            return RelayResponse.fail(profile.getId(), ConnectorType.X, 502, durationMs,
                    ExceptionMessageConstants.X_RELAY_FAILED_PREFIX + safeReason, null);
        }
    }

    private Map<String, String> buildHeaders(
            URI baseUri,
            ConnectorProfile profile,
            String httpMethod,
            Map<String, String> queryParams,
            String transactionId
    ) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HttpConstants.HEADER_ACCEPT, HttpConstants.MIME_APPLICATION_JSON);
        applyAuthHeaders(headers, profile, httpMethod, baseUri, queryParams);
        if (StringUtils.hasText(transactionId)) {
            headers.put(XRelayConstants.HEADER_TRANSACTION_ID, transactionId);
        }
        return headers;
    }

    private void applyAuthHeaders(
            Map<String, String> headers,
            ConnectorProfile profile,
            String httpMethod,
            URI baseUri,
            Map<String, String> queryParams
    ) {
        ConnectorConfig cfg = profile.getConfig();
        if (profile.getAuthMode() == AuthMode.BEARER_TOKEN) {
            if (!StringUtils.hasText(cfg.getBearerToken())) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_BEARER_TOKEN_MISSING);
            }
            headers.put(HttpConstants.HEADER_AUTHORIZATION, HttpConstants.AUTH_PREFIX_BEARER + cfg.getBearerToken());
            return;
        }
        if (profile.getAuthMode() == AuthMode.OAUTH1A) {
            String oauthHeader = OAuth1Signer.buildAuthorizationHeader(
                    httpMethod,
                    baseUri,
                    queryParams,
                    cfg.getApiKey(),
                    cfg.getApiSecret(),
                    cfg.getAccessToken(),
                    cfg.getAccessTokenSecret()
            );
            headers.put(HttpConstants.HEADER_AUTHORIZATION, oauthHeader);
            return;
        }
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
            if (!StringUtils.hasText(cfg.getAuthToken()) || !StringUtils.hasText(cfg.getCt0())) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.CONNECTOR_X_COOKIE_REQUIRED);
            }
            String webBearer = StringUtils.hasText(cfg.getBearerToken())
                    ? cfg.getBearerToken()
                    : DEFAULT_WEB_BEARER_TOKEN;
            String ct0 = cfg.getCt0().trim();
            String authToken = cfg.getAuthToken().trim();
            headers.put(HttpConstants.HEADER_AUTHORIZATION, HttpConstants.AUTH_PREFIX_BEARER + webBearer);
            headers.put(
                    HttpConstants.HEADER_COOKIE,
                    XRelayConstants.COOKIE_AUTH_TOKEN_PREFIX + authToken + XRelayConstants.COOKIE_CT0_SEPARATOR + ct0
            );
            headers.put(XRelayConstants.HEADER_X_CSRF_TOKEN, ct0);
            headers.put(XRelayConstants.HEADER_X_AUTH_TYPE, XRelayConstants.VALUE_OAUTH2_SESSION);
            headers.put(XRelayConstants.HEADER_X_ACTIVE_USER, XRelayConstants.VALUE_YES);
            headers.put(XRelayConstants.HEADER_X_CLIENT_LANGUAGE, XRelayConstants.VALUE_LANG_EN);
            headers.put(HttpConstants.HEADER_ORIGIN, DEFAULT_WEB_BASE_URL);
            headers.put(HttpConstants.HEADER_REFERER, DEFAULT_WEB_BASE_URL + HttpConstants.SLASH);
            headers.put(HttpConstants.HEADER_USER_AGENT, DEFAULT_USER_AGENT);
            return;
        }
        throw new ConnectorException(
                HttpStatus.BAD_REQUEST,
                ExceptionMessageConstants.X_UNSUPPORTED_AUTH_MODE_PREFIX + profile.getAuthMode()
        );
    }

    String resolveGraphqlQueryId(ConnectorConfig cfg, String operationName) {
        return resolveCustomGraphqlQueryId(cfg, operationName)
                .orElseGet(() -> DEFAULT_GRAPHQL_QUERY_IDS.getOrDefault(operationName, operationName));
    }

    Optional<String> resolveCustomGraphqlQueryId(ConnectorConfig cfg, String operationName) {
        if (cfg != null && StringUtils.hasText(cfg.getGraphqlQueryIds())) {
            String[] entries = cfg.getGraphqlQueryIds().split(XRelayConstants.QUERY_ID_SPLIT_REGEX);
            for (String entry : entries) {
                int eq = entry.indexOf('=');
                if (eq > 0 && eq < entry.length() - 1) {
                    String key = entry.substring(0, eq).trim();
                    String val = entry.substring(eq + 1).trim();
                    if (operationName.equalsIgnoreCase(key) && StringUtils.hasText(val)) {
                        return Optional.of(val);
                    }
                }
            }
        }
        return Optional.empty();
    }

    private Map<String, Object> defaultTweetFeatures() {
        Map<String, Object> f = new LinkedHashMap<>();
        for (String key : XRelayConstants.DEFAULT_TWEET_TRUE_FEATURES) {
            f.put(key, true);
        }
        for (String key : XRelayConstants.DEFAULT_TWEET_FALSE_FEATURES) {
            f.put(key, false);
        }
        return f;
    }

    private Map<String, Object> defaultUserFeatures() {
        Map<String, Object> f = new LinkedHashMap<>(defaultTweetFeatures());
        for (String key : XRelayConstants.DEFAULT_USER_EXTRA_TRUE_FEATURES) {
            f.put(key, true);
        }
        for (String key : XRelayConstants.DEFAULT_USER_EXTRA_FALSE_FEATURES) {
            f.put(key, false);
        }
        return f;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            log.warn(LogMessageConstants.X_RELAY_TRANSPORT_WARN, "-", "serialize", ex.getMessage());
            throw new ConnectorException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ExceptionMessageConstants.X_SERIALIZE_PAYLOAD_FAILED
            );
        }
    }

    private String classifyTransportError(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof SocketTimeoutException || cursor instanceof ConnectTimeoutException) {
                return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_TIMEOUT;
            }
            if (cursor instanceof UnknownHostException) {
                return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_DNS;
            }
            if (cursor instanceof ConnectException) {
                return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_CONNECT;
            }
            cursor = (cursor.getCause() == cursor) ? null : cursor.getCause();
        }
        return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_TRANSPORT;
    }

    private Object parseJsonOrText(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            return node;
        } catch (Exception ignored) {
            return body;
        }
    }

    // =========================================================================
    // X 媒体图片校验、分片上传（INIT -> APPEND -> FINALIZE -> STATUS）与 Alt 文本设置
    // =========================================================================

    private RelayResponse executeMediaUpload(ConnectorProfile profile, ValidatedMedia media) {
        long start = System.currentTimeMillis();
        try {
            if (profile.getAuthMode() == AuthMode.BEARER_TOKEN) {
                return uploadMediaChunkedV2(profile, media, start);
            }
            if (profile.getAuthMode() == AuthMode.COOKIE_AUTH || profile.getAuthMode() == AuthMode.OAUTH1A) {
                return uploadMediaChunkedV1OrWeb(profile, media, start);
            }
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.X_UNSUPPORTED_AUTH_MODE_PREFIX + profile.getAuthMode()
            );
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String safeReason = classifyTransportError(ex);
            log.warn(LogMessageConstants.X_RELAY_TRANSPORT_WARN, profile.getId(), XRelayConstants.ACTION_MEDIA_UPLOAD, ex.getMessage());
            activityBuffer.record(
                    profile.getId(), ConnectorType.X,
                    XRelayConstants.ACTION_MEDIA_UPLOAD,
                    false, 502, durationMs, safeReason
            );
            return RelayResponse.fail(profile.getId(), ConnectorType.X, 502, durationMs,
                    ExceptionMessageConstants.X_RELAY_FAILED_PREFIX + safeReason, null);
        }
    }

    /**
     * 通过 X 官方分片媒体上传接口上传图片：
     * - {@code COOKIE_AUTH}：{@code https://upload.x.com/i/media/upload.json}
     * - {@code OAUTH1A}：{@code https://upload.x.com/1.1/media/upload.json}
     */
    private RelayResponse uploadMediaChunkedV1OrWeb(
            ConnectorProfile profile,
            ValidatedMedia media,
            long start
    ) throws Exception {
        ConnectorConfig cfg = profile.getConfig();
        int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, properties.getDefaultTimeoutMs());
        String uploadPath = (profile.getAuthMode() == AuthMode.COOKIE_AUTH)
                ? XRelayConstants.PATH_WEB_MEDIA_UPLOAD
                : XRelayConstants.PATH_V1_MEDIA_UPLOAD;

        // 1. INIT 阶段：申请 media_id
        Map<String, String> initParams = new LinkedHashMap<>();
        initParams.put(XRelayConstants.PARAM_COMMAND, XRelayConstants.COMMAND_INIT);
        initParams.put(XRelayConstants.PARAM_TOTAL_BYTES, String.valueOf(media.bytes().length));
        initParams.put(XRelayConstants.PARAM_MEDIA_TYPE, media.mediaType());
        initParams.put(XRelayConstants.PARAM_MEDIA_CATEGORY, media.mediaCategory());
        OutboundHttpResponse initResp = executeUploadHttp(
                profile, HttpConstants.METHOD_POST, uploadPath, initParams, null, null, timeoutMs
        );
        if (!is2xx(initResp.statusCode())) {
            return recordMediaFailure(profile, initResp.statusCode(), start,
                    ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + initResp.statusCode(),
                    parseJsonOrText(initResp.body()));
        }
        JsonNode initJson = tryReadJson(initResp.body());
        String mediaId = extractMediaIdFromNode(initJson);
        if (!StringUtils.hasText(mediaId)) {
            return recordMediaFailure(profile, 502, start,
                    ExceptionMessageConstants.X_MEDIA_UPLOAD_NO_ID, parseJsonOrText(initResp.body()));
        }
        Long expiresAfterSecs = extractLongField(initJson, XRelayConstants.FIELD_EXPIRES_AFTER_SECS);

        // 2. APPEND 阶段：按 1MB 分片以 multipart/form-data 上传二进制数据
        byte[] allBytes = media.bytes();
        int segmentIndex = 0;
        for (int offset = 0; offset < allBytes.length; offset += XRelayConstants.UPLOAD_CHUNK_BYTES) {
            int end = Math.min(offset + XRelayConstants.UPLOAD_CHUNK_BYTES, allBytes.length);
            byte[] chunk = (offset == 0 && end == allBytes.length)
                    ? allBytes
                    : Arrays.copyOfRange(allBytes, offset, end);

            Map<String, String> appendParams = new LinkedHashMap<>();
            appendParams.put(XRelayConstants.PARAM_COMMAND, XRelayConstants.COMMAND_APPEND);
            appendParams.put(XRelayConstants.PARAM_MEDIA_ID, mediaId);
            appendParams.put(XRelayConstants.PARAM_SEGMENT_INDEX, String.valueOf(segmentIndex));

            OutboundHttpResponse appendResp = executeUploadMultipart(
                    profile, uploadPath, appendParams, media.fileName(), media.mediaType(), chunk, null, timeoutMs
            );
            if (!is2xx(appendResp.statusCode())) {
                return recordMediaFailure(profile, appendResp.statusCode(), start,
                        ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + appendResp.statusCode(),
                        parseJsonOrText(appendResp.body()));
            }
            segmentIndex++;
        }

        // 3. FINALIZE 阶段：提交合并并检查是否需要异步轮询处理状态
        Map<String, String> finalizeParams = new LinkedHashMap<>();
        finalizeParams.put(XRelayConstants.PARAM_COMMAND, XRelayConstants.COMMAND_FINALIZE);
        finalizeParams.put(XRelayConstants.PARAM_MEDIA_ID, mediaId);
        OutboundHttpResponse finalizeResp = executeUploadHttp(
                profile, HttpConstants.METHOD_POST, uploadPath, finalizeParams, null, null, timeoutMs
        );
        if (!is2xx(finalizeResp.statusCode())) {
            return recordMediaFailure(profile, finalizeResp.statusCode(), start,
                    ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + finalizeResp.statusCode(),
                    parseJsonOrText(finalizeResp.body()));
        }
        JsonNode finalizeJson = tryReadJson(finalizeResp.body());
        Long finalizedExpires = extractLongField(finalizeJson, XRelayConstants.FIELD_EXPIRES_AFTER_SECS);
        if (finalizedExpires != null) {
            expiresAfterSecs = finalizedExpires;
        }
        JsonNode processingInfo = extractProcessingInfo(finalizeJson);
        if (processingInfo != null) {
            RelayResponse pollFailure = waitForMediaProcessing(profile, uploadPath, mediaId, processingInfo, timeoutMs, start);
            if (pollFailure != null) {
                return pollFailure;
            }
        }

        // 4. 可选 Alt 文本元数据设置
        boolean altTextApplied = false;
        if (StringUtils.hasText(media.altText())) {
            Map<String, Object> metadataBody = Map.of(
                    XRelayConstants.FIELD_MEDIA_ID, mediaId,
                    XRelayConstants.FIELD_ALT_TEXT, Map.of(XRelayConstants.FIELD_TEXT, media.altText())
            );
            OutboundHttpResponse metaResp;
            if (profile.getAuthMode() == AuthMode.COOKIE_AUTH) {
                // COOKIE_AUTH 元数据接口挂在 https://x.com/i/api/1.1/media/metadata/create.json
                XTargetUris metaUris = targetPolicy.buildXRequestUris(
                        AuthMode.COOKIE_AUTH, HttpConstants.METHOD_POST, XRelayConstants.PATH_WEB_MEDIA_METADATA, null
                );
                String metaJson = writeJson(metadataBody);
                String tid = resolveCookieTransactionId(profile, HttpConstants.METHOD_POST, metaUris.baseUri(), timeoutMs, false);
                Map<String, String> metaHeaders = buildHeaders(metaUris.baseUri(), profile, HttpConstants.METHOD_POST, null, tid);
                metaResp = httpClientFactory.executePublic(
                        cfg, HttpConstants.METHOD_POST, metaUris.fullUri(), metaHeaders,
                        metaJson, HttpConstants.MIME_APPLICATION_JSON, timeoutMs
                );
                if (isCookieRefreshableStatus(metaResp.statusCode())) {
                    String refreshedTid = resolveCookieTransactionId(profile, HttpConstants.METHOD_POST, metaUris.baseUri(), timeoutMs, true);
                    if (StringUtils.hasText(refreshedTid)) {
                        Map<String, String> retryHeaders = buildHeaders(metaUris.baseUri(), profile, HttpConstants.METHOD_POST, null, refreshedTid);
                        metaResp = httpClientFactory.executePublic(
                                cfg, HttpConstants.METHOD_POST, metaUris.fullUri(), retryHeaders,
                                metaJson, HttpConstants.MIME_APPLICATION_JSON, timeoutMs
                        );
                    }
                }
            } else {
                metaResp = executeUploadHttp(
                        profile, HttpConstants.METHOD_POST, XRelayConstants.PATH_V1_MEDIA_METADATA, null,
                        writeJson(metadataBody), HttpConstants.MIME_APPLICATION_JSON, timeoutMs
                );
            }
            if (!is2xx(metaResp.statusCode())) {
                return recordMediaFailure(profile, metaResp.statusCode(), start,
                        ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + metaResp.statusCode(),
                        parseJsonOrText(metaResp.body()));
            }
            altTextApplied = true;
        }

        return recordMediaSuccess(profile, media, mediaId, altTextApplied, expiresAfterSecs, start);
    }

    /**
     * 通过 X API v2 分片媒体上传接口上传图片（面向 OAuth 2.0 User Access Token / {@code BEARER_TOKEN} 模式）。
     */
    private RelayResponse uploadMediaChunkedV2(
            ConnectorProfile profile,
            ValidatedMedia media,
            long start
    ) throws Exception {
        ConnectorConfig cfg = profile.getConfig();
        int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, properties.getDefaultTimeoutMs());

        // 1. INIT 阶段
        Map<String, Object> initBody = new LinkedHashMap<>();
        initBody.put(XRelayConstants.PARAM_TOTAL_BYTES, media.bytes().length);
        initBody.put(XRelayConstants.PARAM_MEDIA_TYPE, media.mediaType());
        initBody.put(XRelayConstants.PARAM_MEDIA_CATEGORY, media.mediaCategory());
        OutboundHttpResponse initResp = executeUploadHttp(
                profile, HttpConstants.METHOD_POST, XRelayConstants.PATH_V2_MEDIA_UPLOAD_INIT, null,
                writeJson(initBody), HttpConstants.MIME_APPLICATION_JSON, timeoutMs
        );
        if (!is2xx(initResp.statusCode())) {
            return recordMediaFailure(profile, initResp.statusCode(), start,
                    ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + initResp.statusCode(),
                    parseJsonOrText(initResp.body()));
        }
        JsonNode initJson = tryReadJson(initResp.body());
        String mediaId = extractMediaIdFromNode(initJson);
        if (!StringUtils.hasText(mediaId)) {
            return recordMediaFailure(profile, 502, start,
                    ExceptionMessageConstants.X_MEDIA_UPLOAD_NO_ID, parseJsonOrText(initResp.body()));
        }
        Long expiresAfterSecs = extractLongField(initJson, XRelayConstants.FIELD_EXPIRES_AFTER_SECS);

        // 2. APPEND 阶段
        String appendPath = XRelayConstants.PATH_V2_MEDIA_UPLOAD_PREFIX + mediaId + XRelayConstants.PATH_V2_MEDIA_UPLOAD_APPEND_SUFFIX;
        byte[] allBytes = media.bytes();
        int segmentIndex = 0;
        for (int offset = 0; offset < allBytes.length; offset += XRelayConstants.UPLOAD_CHUNK_BYTES) {
            int end = Math.min(offset + XRelayConstants.UPLOAD_CHUNK_BYTES, allBytes.length);
            byte[] chunk = (offset == 0 && end == allBytes.length)
                    ? allBytes
                    : Arrays.copyOfRange(allBytes, offset, end);

            Map<String, String> textFields = Map.of(XRelayConstants.PARAM_SEGMENT_INDEX, String.valueOf(segmentIndex));
            OutboundHttpResponse appendResp = executeUploadMultipart(
                    profile, appendPath, null, media.fileName(), media.mediaType(), chunk, textFields, timeoutMs
            );
            if (!is2xx(appendResp.statusCode())) {
                return recordMediaFailure(profile, appendResp.statusCode(), start,
                        ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + appendResp.statusCode(),
                        parseJsonOrText(appendResp.body()));
            }
            segmentIndex++;
        }

        // 3. FINALIZE 阶段
        String finalizePath = XRelayConstants.PATH_V2_MEDIA_UPLOAD_PREFIX + mediaId + XRelayConstants.PATH_V2_MEDIA_UPLOAD_FINALIZE_SUFFIX;
        OutboundHttpResponse finalizeResp = executeUploadHttp(
                profile, HttpConstants.METHOD_POST, finalizePath, null, null, null, timeoutMs
        );
        if (!is2xx(finalizeResp.statusCode())) {
            return recordMediaFailure(profile, finalizeResp.statusCode(), start,
                    ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + finalizeResp.statusCode(),
                    parseJsonOrText(finalizeResp.body()));
        }
        JsonNode finalizeJson = tryReadJson(finalizeResp.body());
        Long finalizedExpires = extractLongField(finalizeJson, XRelayConstants.FIELD_EXPIRES_AFTER_SECS);
        if (finalizedExpires != null) {
            expiresAfterSecs = finalizedExpires;
        }
        JsonNode processingInfo = extractProcessingInfo(finalizeJson);
        if (processingInfo != null) {
            RelayResponse pollFailure = waitForMediaProcessing(
                    profile, XRelayConstants.PATH_V2_MEDIA_UPLOAD_STATUS, mediaId, processingInfo, timeoutMs, start
            );
            if (pollFailure != null) {
                return pollFailure;
            }
        }

        // 4. 可选 Alt 文本元数据设置
        boolean altTextApplied = false;
        if (StringUtils.hasText(media.altText())) {
            Map<String, Object> metadataBody = Map.of(
                    XRelayConstants.FIELD_ID, mediaId,
                    XRelayConstants.FIELD_METADATA, Map.of(
                            XRelayConstants.FIELD_ALT_TEXT, Map.of(XRelayConstants.FIELD_TEXT, media.altText())
                    )
            );
            OutboundHttpResponse metaResp = executeUploadHttp(
                    profile, HttpConstants.METHOD_POST, XRelayConstants.PATH_V2_MEDIA_METADATA, null,
                    writeJson(metadataBody), HttpConstants.MIME_APPLICATION_JSON, timeoutMs
            );
            if (!is2xx(metaResp.statusCode())) {
                return recordMediaFailure(profile, metaResp.statusCode(), start,
                        ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + metaResp.statusCode(),
                        parseJsonOrText(metaResp.body()));
            }
            altTextApplied = true;
        }

        return recordMediaSuccess(profile, media, mediaId, altTextApplied, expiresAfterSecs, start);
    }

    /** 轮询异步处理中的媒体（如 GIF 转码）直至完成，严格受最大轮询次数与等待上限保护 */
    private RelayResponse waitForMediaProcessing(
            ConnectorProfile profile,
            String statusPath,
            String mediaId,
            JsonNode initialInfo,
            int timeoutMs,
            long start
    ) throws Exception {
        JsonNode current = initialInfo;
        for (int attempt = 0; attempt < XRelayConstants.MAX_PROCESSING_POLL_ATTEMPTS; attempt++) {
            String state = current.path(XRelayConstants.FIELD_STATE).asText(RouteConstants.EMPTY);
            if (XRelayConstants.STATE_SUCCEEDED.equalsIgnoreCase(state) || !StringUtils.hasText(state)) {
                return null;
            }
            if (XRelayConstants.STATE_FAILED.equalsIgnoreCase(state)) {
                return recordMediaFailure(profile, 502, start, ExceptionMessageConstants.X_MEDIA_PROCESSING_FAILED, current);
            }
            if (!XRelayConstants.STATE_PENDING.equalsIgnoreCase(state)
                    && !XRelayConstants.STATE_IN_PROGRESS.equalsIgnoreCase(state)) {
                return null;
            }
            int waitSecs = Math.max(0, Math.min(current.path(XRelayConstants.FIELD_CHECK_AFTER_SECS).asInt(1), 5));
            if (waitSecs > 0) {
                try {
                    Thread.sleep(waitSecs * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return recordMediaFailure(profile, 504, start, ExceptionMessageConstants.X_MEDIA_PROCESSING_TIMEOUT, null);
                }
            }
            Map<String, String> statusParams = new LinkedHashMap<>();
            statusParams.put(XRelayConstants.PARAM_COMMAND, XRelayConstants.COMMAND_STATUS);
            statusParams.put(XRelayConstants.PARAM_MEDIA_ID, mediaId);
            OutboundHttpResponse statusResp = executeUploadHttp(
                    profile, HttpConstants.METHOD_GET, statusPath, statusParams, null, null, timeoutMs
            );
            if (!is2xx(statusResp.statusCode())) {
                return recordMediaFailure(profile, statusResp.statusCode(), start,
                        ExceptionMessageConstants.X_API_RETURNED_HTTP_PREFIX + statusResp.statusCode(),
                        parseJsonOrText(statusResp.body()));
            }
            JsonNode nextInfo = extractProcessingInfo(tryReadJson(statusResp.body()));
            if (nextInfo == null) {
                return null;
            }
            current = nextInfo;
        }
        String finalState = current.path(XRelayConstants.FIELD_STATE).asText(RouteConstants.EMPTY);
        if (XRelayConstants.STATE_SUCCEEDED.equalsIgnoreCase(finalState)) {
            return null;
        }
        return recordMediaFailure(profile, 504, start, ExceptionMessageConstants.X_MEDIA_PROCESSING_TIMEOUT, current);
    }

    private OutboundHttpResponse executeUploadHttp(
            ConnectorProfile profile,
            String method,
            String path,
            Map<String, String> queryParams,
            String body,
            String contentType,
            int timeoutMs
    ) throws Exception {
        XTargetUris uris = targetPolicy.buildXUploadUris(profile.getAuthMode(), method, path, queryParams);
        String tid = resolveCookieTransactionId(profile, uris.httpMethod(), uris.baseUri(), timeoutMs, false);
        Map<String, String> headers = buildHeaders(uris.baseUri(), profile, uris.httpMethod(), queryParams, tid);
        OutboundHttpResponse resp = httpClientFactory.executePublic(
                profile.getConfig(), uris.httpMethod(), uris.fullUri(), headers, body, contentType, timeoutMs
        );
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH && isCookieRefreshableStatus(resp.statusCode())) {
            String refreshedTid = resolveCookieTransactionId(profile, uris.httpMethod(), uris.baseUri(), timeoutMs, true);
            if (StringUtils.hasText(refreshedTid)) {
                Map<String, String> retryHeaders = buildHeaders(uris.baseUri(), profile, uris.httpMethod(), queryParams, refreshedTid);
                resp = httpClientFactory.executePublic(
                        profile.getConfig(), uris.httpMethod(), uris.fullUri(), retryHeaders, body, contentType, timeoutMs
                );
            }
        }
        return resp;
    }

    private OutboundHttpResponse executeUploadMultipart(
            ConnectorProfile profile,
            String path,
            Map<String, String> queryParams,
            String fileName,
            String fileContentType,
            byte[] chunk,
            Map<String, String> textFields,
            int timeoutMs
    ) throws Exception {
        XTargetUris uris = targetPolicy.buildXUploadUris(profile.getAuthMode(), HttpConstants.METHOD_POST, path, queryParams);
        String tid = resolveCookieTransactionId(profile, HttpConstants.METHOD_POST, uris.baseUri(), timeoutMs, false);
        Map<String, String> headers = buildHeaders(uris.baseUri(), profile, HttpConstants.METHOD_POST, queryParams, tid);
        OutboundHttpResponse resp = httpClientFactory.executePublicMultipart(
                profile.getConfig(), uris.fullUri(), headers,
                XRelayConstants.MULTIPART_FIELD_MEDIA, fileName, fileContentType, chunk, textFields, timeoutMs
        );
        if (profile.getAuthMode() == AuthMode.COOKIE_AUTH && isCookieRefreshableStatus(resp.statusCode())) {
            String refreshedTid = resolveCookieTransactionId(profile, HttpConstants.METHOD_POST, uris.baseUri(), timeoutMs, true);
            if (StringUtils.hasText(refreshedTid)) {
                Map<String, String> retryHeaders = buildHeaders(uris.baseUri(), profile, HttpConstants.METHOD_POST, queryParams, refreshedTid);
                resp = httpClientFactory.executePublicMultipart(
                        profile.getConfig(), uris.fullUri(), retryHeaders,
                        XRelayConstants.MULTIPART_FIELD_MEDIA, fileName, fileContentType, chunk, textFields, timeoutMs
                );
            }
        }
        return resp;
    }

    private String resolveCookieTransactionId(
            ConnectorProfile profile,
            String httpMethod,
            URI baseUri,
            int timeoutMs,
            boolean forceRefresh
    ) {
        if (profile.getAuthMode() != AuthMode.COOKIE_AUTH) {
            return null;
        }
        String webBaseUrl = targetPolicy.resolveXBaseUri(AuthMode.COOKIE_AUTH).toString();
        String requestPath = StringUtils.hasText(baseUri.getPath()) ? baseUri.getPath() : RouteConstants.ROOT;
        return transactionIdProvider
                .generateHeader(profile, webBaseUrl, httpMethod, requestPath, timeoutMs, forceRefresh)
                .orElse(null);
    }

    private RelayResponse recordMediaSuccess(
            ConnectorProfile profile,
            ValidatedMedia media,
            String mediaId,
            boolean altTextApplied,
            Long expiresAfterSecs,
            long start
    ) {
        long durationMs = System.currentTimeMillis() - start;
        activityBuffer.record(
                profile.getId(), ConnectorType.X,
                XRelayConstants.ACTION_MEDIA_UPLOAD,
                true, 200, durationMs, HttpConstants.SUMMARY_OK
        );
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(XRelayConstants.RESP_MEDIA_ID, mediaId);
        result.put(XRelayConstants.RESP_MEDIA_TYPE, media.mediaType());
        result.put(XRelayConstants.RESP_SIZE_BYTES, media.bytes().length);
        result.put(XRelayConstants.RESP_ALT_TEXT_APPLIED, altTextApplied);
        if (expiresAfterSecs != null) {
            result.put(XRelayConstants.RESP_EXPIRES_AFTER_SECS, expiresAfterSecs);
        }
        return RelayResponse.ok(profile.getId(), ConnectorType.X, 200, durationMs, result);
    }

    private RelayResponse recordMediaFailure(
            ConnectorProfile profile,
            int statusCode,
            long start,
            String errorMessage,
            Object data
    ) {
        long durationMs = System.currentTimeMillis() - start;
        activityBuffer.record(
                profile.getId(), ConnectorType.X,
                XRelayConstants.ACTION_MEDIA_UPLOAD,
                false, statusCode, durationMs, HttpConstants.SUMMARY_HTTP_PREFIX + statusCode
        );
        return RelayResponse.fail(profile.getId(), ConnectorType.X, statusCode, durationMs, errorMessage, data);
    }

    private ValidatedMedia validateAndPrepareMedia(MediaUploadInput input) {
        if (input == null || input.bytes() == null || input.bytes().length == 0) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
        }
        byte[] bytes = input.bytes();
        String detectedMime = detectImageMimeType(bytes);
        if (detectedMime == null) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_UNSUPPORTED_TYPE);
        }
        if (StringUtils.hasText(input.declaredMediaType())) {
            String normalizedDeclared = normalizeDeclaredMime(input.declaredMediaType());
            if (!HttpConstants.ALLOWED_X_IMAGE_MIMES.contains(normalizedDeclared)) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_UNSUPPORTED_TYPE);
            }
            if (!normalizedDeclared.equals(detectedMime)) {
                throw new ConnectorException(
                        HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.X_MEDIA_TYPE_MISMATCH_FMT.formatted(normalizedDeclared, detectedMime)
                );
            }
        }
        int maxBytes = HttpConstants.MIME_IMAGE_GIF.equals(detectedMime)
                ? XRelayConstants.MAX_GIF_BYTES
                : XRelayConstants.MAX_IMAGE_BYTES;
        if (bytes.length > maxBytes) {
            throw new ConnectorException(
                    HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.X_MEDIA_TOO_LARGE_FMT.formatted(maxBytes, detectedMime)
            );
        }
        String cleanAlt = StringUtils.hasText(input.altText()) ? input.altText().trim() : null;
        if (cleanAlt != null && cleanAlt.length() > XRelayConstants.MAX_ALT_TEXT_LENGTH) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_ALT_TEXT_TOO_LONG);
        }
        String category = HttpConstants.MIME_IMAGE_GIF.equals(detectedMime)
                ? XRelayConstants.MEDIA_CATEGORY_TWEET_GIF
                : XRelayConstants.MEDIA_CATEGORY_TWEET_IMAGE;
        return new ValidatedMedia(bytes, detectedMime, category, fileNameForMime(detectedMime), cleanAlt);
    }

    private List<String> normalizeAndValidateMediaIds(List<String> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(mediaIds.size());
        for (String rawId : mediaIds) {
            String trimmed = rawId == null ? RouteConstants.EMPTY : rawId.trim();
            if (!trimmed.matches(XRelayConstants.MEDIA_ID_REGEX)) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_ID_INVALID);
            }
            normalized.add(trimmed);
        }
        return normalized;
    }

    /** 基于二进制文件头魔数精确探测图片类型（拒绝伪造扩展名或 Content-Type） */
    static String detectImageMimeType(byte[] data) {
        if (data == null || data.length < 3) {
            return null;
        }
        // JPEG: FF D8 FF
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return HttpConstants.MIME_IMAGE_JPEG;
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (data.length >= 8
                && (data[0] & 0xFF) == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47
                && data[4] == 0x0D && data[5] == 0x0A && data[6] == 0x1A && data[7] == 0x0A) {
            return HttpConstants.MIME_IMAGE_PNG;
        }
        // GIF: GIF87a 或 GIF89a
        if (data.length >= 6
                && data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8'
                && (data[4] == '7' || data[4] == '9') && data[5] == 'a') {
            return HttpConstants.MIME_IMAGE_GIF;
        }
        // WEBP: RIFF....WEBP
        if (data.length >= 12
                && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return HttpConstants.MIME_IMAGE_WEBP;
        }
        return null;
    }

    private String normalizeDeclaredMime(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) {
            lower = lower.substring(0, semi).trim();
        }
        if (HttpConstants.MIME_IMAGE_JPG_ALIAS.equals(lower)) {
            return HttpConstants.MIME_IMAGE_JPEG;
        }
        return lower;
    }

    private String fileNameForMime(String mime) {
        if (HttpConstants.MIME_IMAGE_PNG.equals(mime)) {
            return XRelayConstants.UPLOAD_DEFAULT_FILENAME + XRelayConstants.EXT_PNG;
        }
        if (HttpConstants.MIME_IMAGE_WEBP.equals(mime)) {
            return XRelayConstants.UPLOAD_DEFAULT_FILENAME + XRelayConstants.EXT_WEBP;
        }
        if (HttpConstants.MIME_IMAGE_GIF.equals(mime)) {
            return XRelayConstants.UPLOAD_DEFAULT_FILENAME + XRelayConstants.EXT_GIF;
        }
        return XRelayConstants.UPLOAD_DEFAULT_FILENAME + XRelayConstants.EXT_JPG;
    }

    private boolean is2xx(int statusCode) {
        return statusCode >= 200 && statusCode < 300;
    }

    private JsonNode tryReadJson(String body) {
        if (!StringUtils.hasText(body)) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String extractMediaIdFromNode(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String directStr = node.path(XRelayConstants.FIELD_MEDIA_ID_STRING).asText(RouteConstants.EMPTY);
        if (StringUtils.hasText(directStr)) {
            return directStr.trim();
        }
        JsonNode directId = node.get(XRelayConstants.FIELD_MEDIA_ID);
        if (directId != null && !directId.isNull() && StringUtils.hasText(directId.asText())) {
            return directId.asText().trim();
        }
        JsonNode dataNode = node.get(XRelayConstants.FIELD_DATA);
        if (dataNode != null && dataNode.isObject()) {
            String v2Id = dataNode.path(XRelayConstants.FIELD_ID).asText(RouteConstants.EMPTY);
            if (StringUtils.hasText(v2Id)) {
                return v2Id.trim();
            }
            String v2MediaStr = dataNode.path(XRelayConstants.FIELD_MEDIA_ID_STRING).asText(RouteConstants.EMPTY);
            if (StringUtils.hasText(v2MediaStr)) {
                return v2MediaStr.trim();
            }
        }
        String fallbackId = node.path(XRelayConstants.FIELD_ID).asText(RouteConstants.EMPTY);
        return StringUtils.hasText(fallbackId) ? fallbackId.trim() : null;
    }

    private Long extractLongField(JsonNode node, String fieldName) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode direct = node.get(fieldName);
        if (direct != null && direct.isNumber()) {
            return direct.asLong();
        }
        JsonNode dataNode = node.get(XRelayConstants.FIELD_DATA);
        if (dataNode != null && dataNode.isObject()) {
            JsonNode nested = dataNode.get(fieldName);
            if (nested != null && nested.isNumber()) {
                return nested.asLong();
            }
        }
        return null;
    }

    private JsonNode extractProcessingInfo(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode direct = node.get(XRelayConstants.FIELD_PROCESSING_INFO);
        if (direct != null && direct.isObject()) {
            return direct;
        }
        JsonNode dataNode = node.get(XRelayConstants.FIELD_DATA);
        if (dataNode != null && dataNode.isObject()) {
            JsonNode nested = dataNode.get(XRelayConstants.FIELD_PROCESSING_INFO);
            if (nested != null && nested.isObject()) {
                return nested;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String extractUploadedMediaId(Object data) {
        if (data instanceof Map<?, ?> map) {
            Object val = map.get(XRelayConstants.RESP_MEDIA_ID);
            return val != null ? val.toString() : null;
        }
        return null;
    }
}
