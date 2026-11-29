package com.muse.connect.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.muse.connect.config.AppProperties;
import com.muse.connect.config.HttpClientFactory;
import com.muse.connect.config.HttpClientFactory.OutboundHttpResponse;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.TelegramRelayConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.OutboundTargetPolicy;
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
import java.nio.channels.UnresolvedAddressException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Telegram 中转核心服务。
 * 同时支持传统 Bot API（BOT_TOKEN，仅限官方 https://api.telegram.org）
 * 与基于 gotd/td 侧车服务的个人账号 MTProto 全能力（USER_SESSION，仅限本机 127.0.0.1 固定端口与路径白名单）。
 */
@Service
public class TelegramRelayService {

    private static final Logger log = LoggerFactory.getLogger(TelegramRelayService.class);

    public static final String DEFAULT_BASE_URL = TelegramRelayConstants.DEFAULT_BASE_URL;

    private final ConnectorService connectorService;
    private final HttpClientFactory httpClientFactory;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final RelayActivityBuffer activityBuffer;
    private final OutboundTargetPolicy targetPolicy;

    public TelegramRelayService(
            ConnectorService connectorService,
            HttpClientFactory httpClientFactory,
            AppProperties properties,
            ObjectMapper objectMapper,
            RelayActivityBuffer activityBuffer,
            OutboundTargetPolicy targetPolicy
    ) {
        this.connectorService = connectorService;
        this.httpClientFactory = httpClientFactory;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.activityBuffer = activityBuffer;
        this.targetPolicy = targetPolicy;
    }

    /**
     * 发送或回复文本消息，自动根据连接器认证模式路由至 Bot API 或个人账号 MTProto 桥接服务。
     */
    public RelayResponse sendMessage(
            String profileId,
            String chatId,
            String text,
            String parseMode,
            Boolean disableNotification,
            Long replyToMessageId
    ) {
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.TELEGRAM);
        ConnectorConfig cfg = profile.getConfig();
        String targetChatId = resolveChatId(chatId, cfg);
        if (!StringUtils.hasText(text)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_TEXT_REQUIRED);
        }
        String effectiveParseMode = StringUtils.hasText(parseMode) ? parseMode.trim() : cfg.getParseMode();

        if (profile.getAuthMode() == AuthMode.USER_SESSION) {
            Map<String, Object> payload = buildUserBridgePayload(cfg);
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_TEXT, text);
            if (StringUtils.hasText(effectiveParseMode)) {
                payload.put(TelegramRelayConstants.BRIDGE_FIELD_PARSE_MODE, effectiveParseMode);
            }
            if (Boolean.TRUE.equals(disableNotification)) {
                payload.put(TelegramRelayConstants.BRIDGE_FIELD_DISABLE_NOTIFICATION, true);
            }
            if (replyToMessageId != null && replyToMessageId > 0) {
                payload.put(TelegramRelayConstants.BRIDGE_FIELD_REPLY_TO_MESSAGE_ID, replyToMessageId);
            }
            return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_SEND, TelegramRelayConstants.ACTION_USER_SEND, payload);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.FIELD_CHAT_ID, targetChatId);
        payload.put(TelegramRelayConstants.FIELD_TEXT, text);
        if (StringUtils.hasText(effectiveParseMode)) {
            payload.put(TelegramRelayConstants.FIELD_PARSE_MODE, effectiveParseMode);
        }
        if (disableNotification != null) {
            payload.put(TelegramRelayConstants.FIELD_DISABLE_NOTIFICATION, disableNotification);
        }
        if (replyToMessageId != null) {
            payload.put(TelegramRelayConstants.FIELD_REPLY_PARAMETERS, Map.of(TelegramRelayConstants.FIELD_MESSAGE_ID, replyToMessageId));
        }
        return executeBotMethod(profile, TelegramRelayConstants.METHOD_SEND_MESSAGE, payload, true);
    }

    /**
     * 拉取机器人更新（仅 BOT_TOKEN 模式）。
     */
    public RelayResponse getUpdates(String profileId, Long offset, Integer limit, Integer timeoutSeconds) {
        ConnectorProfile profile = requireBotProfile(profileId);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (offset != null) {
            payload.put(TelegramRelayConstants.FIELD_OFFSET, offset);
        }
        if (limit != null) {
            payload.put(TelegramRelayConstants.FIELD_LIMIT, Math.max(1, Math.min(limit, 100)));
        }
        if (timeoutSeconds != null) {
            payload.put(TelegramRelayConstants.FIELD_TIMEOUT, Math.max(0, Math.min(timeoutSeconds, 30)));
        }
        return executeBotMethod(profile, TelegramRelayConstants.METHOD_GET_UPDATES, payload, true);
    }

    /**
     * 调用白名单内的 Bot API 业务方法（仅 BOT_TOKEN 模式；受全局安全业务白名单与 Profile 子集白名单双重约束）。
     */
    public RelayResponse callMethod(String profileId, String method, Map<String, Object> payload) {
        ConnectorProfile profile = requireBotProfile(profileId);
        return executeBotMethod(profile, method, payload, true);
    }

    // =========================================================================
    // Telegram 个人账号 MTProto (gotd/td) 专属能力
    // =========================================================================

    /**
     * 获取当前个人账号的对话/群组/超级群/频道列表，并预热 Peer 缓存。
     */
    public RelayResponse getDialogs(String profileId, Integer limit, Integer offsetDate, Integer folderId) {
        ConnectorProfile profile = requireUserProfile(profileId);
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        if (limit != null) {
            payload.put(TelegramRelayConstants.FIELD_LIMIT, Math.max(1, Math.min(limit, 100)));
        }
        if (offsetDate != null && offsetDate > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_OFFSET_DATE, offsetDate);
        }
        if (folderId != null && folderId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_FOLDER_ID, folderId);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_DIALOGS, TelegramRelayConstants.ACTION_USER_DIALOGS, payload);
    }

    /**
     * 读取指定群组、频道或私聊的历史消息。
     */
    public RelayResponse getHistory(String profileId, String chatId, Integer limit, Integer offsetId, Integer minId, Integer maxId) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String targetChatId = resolveChatId(chatId, profile.getConfig());
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
        if (limit != null) {
            payload.put(TelegramRelayConstants.FIELD_LIMIT, Math.max(1, Math.min(limit, 100)));
        }
        if (offsetId != null && offsetId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_OFFSET_ID, offsetId);
        }
        if (minId != null && minId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_MIN_ID, minId);
        }
        if (maxId != null && maxId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_MAX_ID, maxId);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_HISTORY, TelegramRelayConstants.ACTION_USER_HISTORY, payload);
    }

    /**
     * 在指定群组内或全账号范围内搜索历史消息。
     */
    public RelayResponse searchMessages(String profileId, String chatId, String query, Integer limit, Integer offsetId) {
        ConnectorProfile profile = requireUserProfile(profileId);
        if (!StringUtils.hasText(query)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_SEARCH_QUERY_REQUIRED);
        }
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        if (StringUtils.hasText(chatId)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, chatId.trim());
        }
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_QUERY, query.trim());
        if (limit != null) {
            payload.put(TelegramRelayConstants.FIELD_LIMIT, Math.max(1, Math.min(limit, 100)));
        }
        if (offsetId != null && offsetId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_OFFSET_ID, offsetId);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_SEARCH, TelegramRelayConstants.ACTION_USER_SEARCH, payload);
    }

    /**
     * 编辑已发送的消息内容。
     */
    public RelayResponse editMessage(String profileId, String chatId, Integer messageId, String text, String parseMode) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String targetChatId = resolveChatId(chatId, profile.getConfig());
        if (messageId == null || messageId <= 0) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_MESSAGE_ID_REQUIRED);
        }
        if (!StringUtils.hasText(text)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_TEXT_REQUIRED);
        }
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_MESSAGE_ID, messageId);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_TEXT, text);
        String effectiveParseMode = StringUtils.hasText(parseMode) ? parseMode.trim() : profile.getConfig().getParseMode();
        if (StringUtils.hasText(effectiveParseMode)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_PARSE_MODE, effectiveParseMode);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_EDIT, TelegramRelayConstants.ACTION_USER_EDIT, payload);
    }

    /**
     * 删除一条或多条消息。
     */
    public RelayResponse deleteMessages(String profileId, String chatId, List<Integer> messageIds, Boolean revoke) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String targetChatId = resolveChatId(chatId, profile.getConfig());
        if (messageIds == null || messageIds.isEmpty()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_MESSAGE_IDS_REQUIRED);
        }
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_MESSAGE_IDS, messageIds);
        if (revoke != null) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_REVOKE, revoke);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_DELETE, TelegramRelayConstants.ACTION_USER_DELETE, payload);
    }

    /**
     * 转发消息到另一个聊天或群组。
     */
    public RelayResponse forwardMessages(
            String profileId,
            String fromChatId,
            String toChatId,
            List<Integer> messageIds,
            Boolean dropAuthor,
            Boolean silent
    ) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String resolvedTo = StringUtils.hasText(toChatId) ? toChatId.trim() : profile.getConfig().getDefaultChatId();
        if (!StringUtils.hasText(fromChatId) || !StringUtils.hasText(resolvedTo)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_FORWARD_CHATS_REQUIRED);
        }
        if (messageIds == null || messageIds.isEmpty()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_MESSAGE_IDS_REQUIRED);
        }
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_FROM_CHAT_ID, fromChatId.trim());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_TO_CHAT_ID, resolvedTo);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_MESSAGE_IDS, messageIds);
        if (Boolean.TRUE.equals(dropAuthor)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_DROP_AUTHOR, true);
        }
        if (Boolean.TRUE.equals(silent)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_SILENT, true);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_FORWARD, TelegramRelayConstants.ACTION_USER_FORWARD, payload);
    }

    /**
     * 标记指定群组/聊天的消息已读。
     */
    public RelayResponse markRead(String profileId, String chatId, Integer maxId) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String targetChatId = resolveChatId(chatId, profile.getConfig());
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
        if (maxId != null && maxId > 0) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_MAX_ID, maxId);
        }
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_READ, TelegramRelayConstants.ACTION_USER_READ, payload);
    }

    /**
     * 解析 @username 或 chatId 获取实体详情。
     */
    public RelayResponse resolveChat(String profileId, String chatId) {
        ConnectorProfile profile = requireUserProfile(profileId);
        String targetChatId = resolveChatId(chatId, profile.getConfig());
        Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_CHAT_ID, targetChatId);
        return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_RESOLVE, TelegramRelayConstants.ACTION_USER_RESOLVE, payload);
    }

    // =========================================================================
    // 控制台/API 交互式登录辅助方法（用于获取个人账号 StringSession）
    // =========================================================================

    /**
     * 转发至 gotd/td 侧车发起手机号验证码登录。
     */
    public Object startUserAuth(
            Integer apiId,
            String apiHash,
            String phone,
            String bridgeUrl,
            String bridgeToken,
            String proxyHost,
            Integer proxyPort
    ) {
        if (apiId == null || apiId <= 0 || !StringUtils.hasText(apiHash) || !StringUtils.hasText(phone)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_AUTH_START_REQUIRED);
        }
        targetPolicy.rejectConnectorOrRequestProxy(proxyHost, proxyPort);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_ID, apiId);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_HASH, apiHash.trim());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_PHONE, phone.trim());
        URI uri = targetPolicy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_AUTH_START, bridgeUrl);
        return invokeRawBridge(uri, resolveBridgeToken(bridgeToken), payload);
    }

    /**
     * 转发至 gotd/td 侧车提交验证码与可选 2FA 密码，换取持久化 Session 字符串。
     */
    public Object verifyUserAuth(
            String loginId,
            String code,
            String password,
            String bridgeUrl,
            String bridgeToken
    ) {
        if (!StringUtils.hasText(loginId)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_AUTH_VERIFY_REQUIRED);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_LOGIN_ID, loginId.trim());
        if (StringUtils.hasText(code)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_CODE, code.trim());
        }
        if (StringUtils.hasText(password)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_PASSWORD, password);
        }
        URI uri = targetPolicy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_AUTH_VERIFY, bridgeUrl);
        return invokeRawBridge(uri, resolveBridgeToken(bridgeToken), payload);
    }

    /**
     * 转发至 gotd/td 侧车发起 Telegram 二维码扫码登录，并自动生成可直接展示的 SVG 二维码。
     */
    public Object startQrUserAuth(
            Integer apiId,
            String apiHash,
            String bridgeUrl,
            String bridgeToken,
            String proxyHost,
            Integer proxyPort
    ) {
        if (apiId == null || apiId <= 0 || !StringUtils.hasText(apiHash)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_QR_START_REQUIRED);
        }
        targetPolicy.rejectConnectorOrRequestProxy(proxyHost, proxyPort);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_ID, apiId);
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_HASH, apiHash.trim());
        URI uri = targetPolicy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_AUTH_QR_START, bridgeUrl);
        Object resp = invokeRawBridge(uri, resolveBridgeToken(bridgeToken), payload);
        return attachQrSvgIfPresent(resp);
    }

    /**
     * 轮询 Telegram 二维码扫码登录状态；若开启 2FA 则附带 password 完成二次校验。
     */
    public Object pollQrUserAuth(
            String qrLoginId,
            String password,
            String bridgeUrl,
            String bridgeToken
    ) {
        if (!StringUtils.hasText(qrLoginId)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_QR_POLL_REQUIRED);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_QR_LOGIN_ID, qrLoginId.trim());
        if (StringUtils.hasText(password)) {
            payload.put(TelegramRelayConstants.BRIDGE_FIELD_PASSWORD, password);
        }
        URI uri = targetPolicy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_AUTH_QR_POLL, bridgeUrl);
        Object resp = invokeRawBridge(uri, resolveBridgeToken(bridgeToken), payload);
        return attachQrSvgIfPresent(resp);
    }

    private Object attachQrSvgIfPresent(Object resp) {
        if (resp instanceof ObjectNode root) {
            JsonNode target = root.has(TelegramRelayConstants.FIELD_RESULT)
                    ? root.get(TelegramRelayConstants.FIELD_RESULT)
                    : root;
            if (target instanceof ObjectNode targetObj && targetObj.has(TelegramRelayConstants.BRIDGE_FIELD_QR_URL)) {
                String qrUrl = targetObj.get(TelegramRelayConstants.BRIDGE_FIELD_QR_URL).asText();
                if (StringUtils.hasText(qrUrl)) {
                    targetObj.put(TelegramRelayConstants.BRIDGE_FIELD_QR_SVG, QrCodeSvgEncoder.encodeToSvg(qrUrl));
                }
            }
        }
        return resp;
    }

    /**
     * 执行连接器连通性测试（Bot 模式调 getMe，个人账号模式调侧车 /bridge/me）。
     */
    public RelayResponse test(ConnectorProfile profile) {
        if (profile.getAuthMode() == AuthMode.USER_SESSION) {
            Map<String, Object> payload = buildUserBridgePayload(profile.getConfig());
            return executeUserBridge(profile, TelegramRelayConstants.BRIDGE_PATH_ME, TelegramRelayConstants.ACTION_USER_ME, payload);
        }
        return executeBotMethod(profile, TelegramRelayConstants.METHOD_GET_ME, Map.of(), false);
    }

    // =========================================================================
    // 内部执行逻辑
    // =========================================================================

    private ConnectorProfile requireBotProfile(String profileId) {
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.TELEGRAM);
        if (profile.getAuthMode() != AuthMode.BOT_TOKEN) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_BOT_TOKEN_ONLY);
        }
        return profile;
    }

    private ConnectorProfile requireUserProfile(String profileId) {
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.TELEGRAM);
        if (profile.getAuthMode() != AuthMode.USER_SESSION) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_USER_SESSION_ONLY);
        }
        return profile;
    }

    private String resolveChatId(String chatId, ConnectorConfig cfg) {
        String targetChatId = StringUtils.hasText(chatId) ? chatId.trim() : cfg.getDefaultChatId();
        if (!StringUtils.hasText(targetChatId)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_CHAT_ID_REQUIRED);
        }
        return targetChatId;
    }

    private Map<String, Object> buildUserBridgePayload(ConnectorConfig cfg) {
        if (cfg.getTelegramApiId() == null || cfg.getTelegramApiId() <= 0
                || !StringUtils.hasText(cfg.getTelegramApiHash())
                || !StringUtils.hasText(cfg.getTelegramSession())) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.TELEGRAM_USER_CREDENTIALS_MISSING);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_ID, cfg.getTelegramApiId());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_API_HASH, cfg.getTelegramApiHash());
        payload.put(TelegramRelayConstants.BRIDGE_FIELD_SESSION_STRING, cfg.getTelegramSession());
        return payload;
    }

    private String resolveBridgeToken(String overrideToken) {
        return StringUtils.hasText(overrideToken) ? overrideToken.trim() : properties.getTelegramBridgeToken();
    }

    /**
     * 调用本机 gotd/td 侧车服务：仅允许直连服务端配置的 127.0.0.1 固定端口与 /bridge/* 路径白名单，
     * 严禁自定义 bridgeUrl 覆盖，严禁跟随重定向，严禁走业务代理。
     */
    private RelayResponse executeUserBridge(
            ConnectorProfile profile,
            String bridgePath,
            String action,
            Map<String, Object> payload
    ) {
        long start = System.currentTimeMillis();
        ConnectorConfig cfg = profile.getConfig();
        URI uri = targetPolicy.resolvePinnedBridgeUri(bridgePath, cfg.getApiBaseUrl());
        String baseUrl = uri.getScheme() + "://" + uri.getAuthority();
        String bridgeToken = resolveBridgeToken(cfg.getTelegramBridgeToken());

        try {
            String jsonBody = objectMapper.writeValueAsString(payload);
            int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, Math.max(properties.getDefaultTimeoutMs(), 30000));
            Map<String, String> headers = buildBridgeHeaders(bridgeToken);
            OutboundHttpResponse resp = httpClientFactory.executeBridge(uri, headers, jsonBody, timeoutMs);
            long durationMs = System.currentTimeMillis() - start;

            Object parsed = parseJsonOrText(resp.body());
            boolean apiOk = resp.statusCode() >= 200 && resp.statusCode() < 300;
            String errMsg = ExceptionMessageConstants.TELEGRAM_API_ERROR;
            if (parsed instanceof JsonNode node) {
                if (node.has(TelegramRelayConstants.FIELD_OK)) {
                    apiOk = apiOk && node.get(TelegramRelayConstants.FIELD_OK).asBoolean(false);
                }
                if (!apiOk && node.has(TelegramRelayConstants.FIELD_ERROR)) {
                    errMsg = ExceptionMessageConstants.TELEGRAM_BRIDGE_ERROR_PREFIX
                            + node.get(TelegramRelayConstants.FIELD_ERROR).asText();
                }
            }

            activityBuffer.record(
                    profile.getId(), ConnectorType.TELEGRAM,
                    action, apiOk, resp.statusCode(), durationMs,
                    apiOk ? HttpConstants.SUMMARY_OK : (HttpConstants.SUMMARY_HTTP_PREFIX + resp.statusCode())
            );
            return apiOk
                    ? RelayResponse.ok(profile.getId(), ConnectorType.TELEGRAM, resp.statusCode(), durationMs, parsed)
                    : RelayResponse.fail(profile.getId(), ConnectorType.TELEGRAM, resp.statusCode(), durationMs, errMsg, parsed);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            log.warn(LogMessageConstants.TELEGRAM_BRIDGE_TRANSPORT_WARN, profile.getId(), action, redactBotToken(ex.getMessage()));
            String errMsg = formatBridgeTransportError(baseUrl, ex);
            activityBuffer.record(profile.getId(), ConnectorType.TELEGRAM, action, false, 502, durationMs, classifyTransportError(ex));
            return RelayResponse.fail(profile.getId(), ConnectorType.TELEGRAM, 502, durationMs, errMsg, null);
        }
    }

    private Object invokeRawBridge(URI uri, String bridgeToken, Map<String, Object> payload) {
        String baseUrl = uri.getScheme() + "://" + uri.getAuthority();
        try {
            int timeoutMs = Math.max(properties.getDefaultTimeoutMs(), 45000);
            String jsonBody = objectMapper.writeValueAsString(payload);
            Map<String, String> headers = buildBridgeHeaders(bridgeToken);
            OutboundHttpResponse resp = httpClientFactory.executeBridge(uri, headers, jsonBody, timeoutMs);
            Object parsed = parseJsonOrText(resp.body());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String msg = (parsed instanceof JsonNode node && node.has(TelegramRelayConstants.FIELD_ERROR))
                        ? node.get(TelegramRelayConstants.FIELD_ERROR).asText()
                        : (HttpConstants.SUMMARY_HTTP_PREFIX + resp.statusCode());
                throw new ConnectorException(HttpStatus.BAD_GATEWAY, ExceptionMessageConstants.TELEGRAM_BRIDGE_ERROR_PREFIX + msg);
            }
            return parsed;
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn(LogMessageConstants.TELEGRAM_BRIDGE_TRANSPORT_WARN, "-", uri.getPath(), redactBotToken(ex.getMessage()));
            throw new ConnectorException(HttpStatus.BAD_GATEWAY, formatBridgeTransportError(baseUrl, ex));
        }
    }

    private Map<String, String> buildBridgeHeaders(String bridgeToken) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HttpConstants.HEADER_ACCEPT, HttpConstants.MIME_APPLICATION_JSON);
        if (StringUtils.hasText(bridgeToken)) {
            headers.put(TelegramRelayConstants.HEADER_BRIDGE_TOKEN, bridgeToken);
        }
        return headers;
    }

    private RelayResponse executeBotMethod(
            ConnectorProfile profile,
            String method,
            Map<String, Object> payload,
            boolean enforceProfileMethods
    ) {
        long start = System.currentTimeMillis();
        ConnectorConfig cfg = profile.getConfig();
        // 先校验全局安全业务方法白名单与可选 Profile 子集白名单（禁止 setWebhook / logOut 等管理类方法）
        String safeMethod = targetPolicy.validateTelegramBotMethod(cfg, method, enforceProfileMethods);
        // 强制固定走官方 https://api.telegram.org，杜绝自定义 API Base URL 导致的 SSRF 与 Bot Token 泄露
        URI uri = targetPolicy.buildTelegramBotUri(cfg.getBotToken(), safeMethod);

        try {
            String jsonBody = objectMapper.writeValueAsString(payload != null ? payload : Map.of());
            int timeoutMs = httpClientFactory.resolveTimeoutMs(cfg, properties.getDefaultTimeoutMs());
            Map<String, String> headers = Map.of(HttpConstants.HEADER_ACCEPT, HttpConstants.MIME_APPLICATION_JSON);
            OutboundHttpResponse resp = httpClientFactory.executePublic(
                    cfg,
                    HttpConstants.METHOD_POST,
                    uri,
                    headers,
                    jsonBody,
                    HttpConstants.MIME_APPLICATION_JSON,
                    timeoutMs
            );
            long durationMs = System.currentTimeMillis() - start;

            Object parsed = parseJsonOrText(resp.body());
            boolean apiOk = resp.statusCode() >= 200 && resp.statusCode() < 300;
            if (parsed instanceof JsonNode node && node.has(TelegramRelayConstants.FIELD_OK)) {
                apiOk = apiOk && node.get(TelegramRelayConstants.FIELD_OK).asBoolean(false);
            }

            activityBuffer.record(
                    profile.getId(), ConnectorType.TELEGRAM,
                    safeMethod, apiOk, resp.statusCode(), durationMs,
                    apiOk ? HttpConstants.SUMMARY_OK : (HttpConstants.SUMMARY_HTTP_PREFIX + resp.statusCode())
            );
            return apiOk
                    ? RelayResponse.ok(profile.getId(), ConnectorType.TELEGRAM, resp.statusCode(), durationMs, parsed)
                    : RelayResponse.fail(profile.getId(), ConnectorType.TELEGRAM, resp.statusCode(), durationMs,
                    ExceptionMessageConstants.TELEGRAM_API_ERROR, parsed);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String safeReason = classifyTransportError(ex);
            log.warn(LogMessageConstants.TELEGRAM_BOT_TRANSPORT_WARN, profile.getId(), safeMethod, redactBotToken(ex.getMessage()));
            activityBuffer.record(profile.getId(), ConnectorType.TELEGRAM, safeMethod, false, 502, durationMs, safeReason);
            return RelayResponse.fail(profile.getId(), ConnectorType.TELEGRAM, 502, durationMs,
                    ExceptionMessageConstants.TELEGRAM_RELAY_FAILED_PREFIX + safeReason, null);
        }
    }

    /**
     * 将调用本机 gotd/td 侧车时的底层网络异常格式化为安全可读提示，绝不向调用方透出原始异常消息。
     */
    private String formatBridgeTransportError(String baseUrl, Exception ex) {
        if (hasCause(ex, ConnectException.class)
                || hasCause(ex, UnknownHostException.class)
                || hasCause(ex, UnresolvedAddressException.class)) {
            return String.format(ExceptionMessageConstants.TELEGRAM_BRIDGE_UNREACHABLE_FMT, baseUrl);
        }
        if (hasCause(ex, SocketTimeoutException.class)
                || hasCause(ex, ConnectTimeoutException.class)) {
            return String.format(ExceptionMessageConstants.TELEGRAM_BRIDGE_TIMEOUT_SAFE_FMT, baseUrl);
        }
        return ExceptionMessageConstants.TELEGRAM_BRIDGE_TRANSPORT_FAILED;
    }

    private String classifyTransportError(Throwable ex) {
        if (hasCause(ex, SocketTimeoutException.class) || hasCause(ex, ConnectTimeoutException.class)) {
            return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_TIMEOUT;
        }
        if (hasCause(ex, UnknownHostException.class) || hasCause(ex, UnresolvedAddressException.class)) {
            return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_DNS;
        }
        if (hasCause(ex, ConnectException.class)) {
            return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_CONNECT;
        }
        return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_TRANSPORT;
    }

    /** 脱敏日志中可能包含的 /bot<token>/ 路径片段，防止 Bot Token 落入服务端日志 */
    private String redactBotToken(String rawMessage) {
        if (!StringUtils.hasText(rawMessage)) {
            return ExceptionMessageConstants.SAFE_ERR_UPSTREAM_TRANSPORT;
        }
        return rawMessage.replaceAll(
                ExceptionMessageConstants.TELEGRAM_BOT_TOKEN_LOG_REGEX,
                ExceptionMessageConstants.TELEGRAM_BOT_TOKEN_LOG_MASK
        );
    }

    private boolean hasCause(Throwable ex, Class<? extends Throwable> targetType) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (targetType.isInstance(cursor)) {
                return true;
            }
            cursor = (cursor.getCause() == cursor) ? null : cursor.getCause();
        }
        return false;
    }

    private Object parseJsonOrText(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            return body;
        }
    }
}
