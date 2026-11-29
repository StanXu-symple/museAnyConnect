package com.muse.connect.controller;

import com.muse.connect.aidoc.AiApiGroup;
import com.muse.connect.aidoc.AiDocMeta;
import com.muse.connect.aidoc.AiEndpoint;
import com.muse.connect.aidoc.AiField;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.WebViewConstants;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayExecutionRecord;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.model.SystemStats;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.ApiAccess;
import com.muse.connect.service.AdminAuthService;
import com.muse.connect.service.ApiKeyService.AuthenticatedPrincipal;
import com.muse.connect.service.ConnectorException;
import com.muse.connect.service.ConnectorService;
import com.muse.connect.service.TelegramRelayService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

@RestController
@RequestMapping(RouteConstants.API_BASE)
@AiApiGroup(AiDocMeta.GROUP_CONNECTOR_DISCOVERY)
public class ConnectorApiController {

    private final ConnectorService connectorService;
    private final RelayActivityBuffer activityBuffer;
    private final AdminAuthService adminAuthService;
    private final TelegramRelayService telegramRelayService;

    public ConnectorApiController(
            ConnectorService connectorService,
            RelayActivityBuffer activityBuffer,
            AdminAuthService adminAuthService,
            TelegramRelayService telegramRelayService
    ) {
        this.connectorService = connectorService;
        this.activityBuffer = activityBuffer;
        this.adminAuthService = adminAuthService;
        this.telegramRelayService = telegramRelayService;
    }

    /** Telegram 个人账号交互登录发送验证码请求体 */
    public record TelegramAuthStartRequest(
            Integer apiId,
            String apiHash,
            String phone,
            String bridgeUrl,
            String bridgeToken,
            String proxyHost,
            Integer proxyPort
    ) {
    }

    /** Telegram 个人账号交互登录提交验证码或两步验证密码请求体 */
    public record TelegramAuthVerifyRequest(
            String loginId,
            String code,
            String password,
            String bridgeUrl,
            String bridgeToken
    ) {
    }

    /** Telegram 个人账号二维码登录发起请求体 */
    public record TelegramQrStartRequest(
            Integer apiId,
            String apiHash,
            String bridgeUrl,
            String bridgeToken,
            String proxyHost,
            Integer proxyPort
    ) {
    }

    /** Telegram 个人账号二维码登录轮询或 2FA 密码提交请求体 */
    public record TelegramQrPollRequest(
            String qrLoginId,
            String password,
            String bridgeUrl,
            String bridgeToken
    ) {
    }

    @AiEndpoint(AiDocMeta.EP_CONNECTOR_LIST)
    @ApiAccess(scope = ApiKeyScope.CONNECTORS_READ)
    @GetMapping(RouteConstants.API_CONNECTORS)
    public List<ConnectorProfile> list(HttpServletRequest request) {
        List<ConnectorProfile> all = connectorService.listMasked();
        if (request.getAttribute(RelayAuthFilter.REQUEST_API_KEY_ATTR) instanceof AuthenticatedPrincipal principal
                && !principal.allowedProfileIds().isEmpty()) {
            return all.stream()
                    .filter(profile -> principal.allowedProfileIds().contains(profile.getId()))
                    .toList();
        }
        return all;
    }

    @AiEndpoint(AiDocMeta.EP_CONNECTOR_GET)
    @ApiAccess(scope = ApiKeyScope.CONNECTORS_READ, profileIdParam = SecurityConstants.PATH_VAR_ID)
    @GetMapping(RouteConstants.API_CONNECTOR_BY_ID)
    public ConnectorProfile get(@PathVariable @AiField(AiDocMeta.FIELD_CONNECTOR_ID) String id) {
        return connectorService.getMasked(id);
    }

    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_CONNECTORS)
    public ConnectorProfile upsert(@Valid @RequestBody ConnectorProfile profile) {
        return connectorService.upsert(profile);
    }

    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_CONNECTOR_TOGGLE)
    public Map<String, Object> toggle(@PathVariable String id) {
        boolean enabled = connectorService.toggleEnabled(id);
        return Map.of(WebViewConstants.KEY_ID, id, WebViewConstants.KEY_ENABLED, enabled);
    }

    @AiEndpoint(AiDocMeta.EP_CONNECTOR_TEST)
    @ApiAccess(scope = ApiKeyScope.CONNECTORS_READ, profileIdParam = SecurityConstants.PATH_VAR_ID)
    @PostMapping(RouteConstants.API_CONNECTOR_TEST)
    public RelayResponse test(@PathVariable @AiField(AiDocMeta.FIELD_CONNECTOR_ID) String id) {
        return connectorService.testConnection(id);
    }

    @ApiAccess(adminOnly = true)
    @DeleteMapping(RouteConstants.API_CONNECTOR_BY_ID)
    public Map<String, Object> delete(@PathVariable String id) {
        connectorService.delete(id);
        return Map.of(WebViewConstants.KEY_DELETED, true, WebViewConstants.KEY_ID, id);
    }

    @ApiAccess(adminOnly = true)
    @GetMapping(RouteConstants.API_CONNECTOR_EXPORT)
    public ResponseEntity<List<ConnectorProfile>> exportJson() {
        if (!adminAuthService.isAllowRawExport()) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.API_RAW_EXPORT_DISABLED);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, HttpConstants.CONTENT_DISPOSITION_EXPORT_JSON)
                .header(HttpHeaders.CACHE_CONTROL, SecurityConstants.VALUE_NO_STORE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(connectorService.exportAllRaw());
    }

    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_CONNECTOR_IMPORT)
    public Map<String, Object> importJson(@RequestBody List<ConnectorProfile> profiles) {
        connectorService.importAll(profiles);
        return Map.of(WebViewConstants.KEY_IMPORTED, profiles != null ? profiles.size() : 0);
    }

    /** 发起 Telegram 个人账号验证码登录（仅管理员会话调用） */
    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_TELEGRAM_AUTH_START)
    public Object startTelegramUserAuth(@RequestBody TelegramAuthStartRequest req) {
        return telegramRelayService.startUserAuth(
                req.apiId(),
                req.apiHash(),
                req.phone(),
                req.bridgeUrl(),
                req.bridgeToken(),
                req.proxyHost(),
                req.proxyPort()
        );
    }

    /** 提交 Telegram 登录验证码及可选 2FA 云密码，换取持久化 Session 字符串（仅管理员会话调用） */
    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_TELEGRAM_AUTH_VERIFY)
    public Object verifyTelegramUserAuth(@RequestBody TelegramAuthVerifyRequest req) {
        return telegramRelayService.verifyUserAuth(
                req.loginId(),
                req.code(),
                req.password(),
                req.bridgeUrl(),
                req.bridgeToken()
        );
    }

    /** 发起 Telegram 个人账号二维码扫码登录（免收验证码，仅管理员会话调用） */
    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_TELEGRAM_AUTH_QR_START)
    public Object startTelegramQrAuth(@RequestBody TelegramQrStartRequest req) {
        return telegramRelayService.startQrUserAuth(
                req.apiId(),
                req.apiHash(),
                req.bridgeUrl(),
                req.bridgeToken(),
                req.proxyHost(),
                req.proxyPort()
        );
    }

    /** 轮询 Telegram 二维码扫码状态或提交 2FA 云密码，换取持久化 Session 字符串（仅管理员会话调用） */
    @ApiAccess(adminOnly = true)
    @PostMapping(RouteConstants.API_TELEGRAM_AUTH_QR_POLL)
    public Object pollTelegramQrAuth(@RequestBody TelegramQrPollRequest req) {
        return telegramRelayService.pollQrUserAuth(
                req.qrLoginId(),
                req.password(),
                req.bridgeUrl(),
                req.bridgeToken()
        );
    }

    @AiEndpoint(AiDocMeta.EP_SYSTEM_STATS)
    @ApiAccess(scope = ApiKeyScope.CONNECTORS_READ)
    @GetMapping(RouteConstants.API_STATS)
    public Map<String, Object> stats(HttpServletRequest request) {
        if (request.getAttribute(RelayAuthFilter.REQUEST_API_KEY_ATTR) instanceof AuthenticatedPrincipal principal) {
            // API Key 调用按 allowedProfileIds 与已授予的 relay Scope 严格隔离，
            // 既不泄漏其他 Profile 统计与活动记录，也不暴露全局 SQLite 大小与宿主机 JVM 内存遥测
            List<ConnectorProfile> visibleProfiles = connectorService.listMasked().stream()
                    .filter(profile -> principal.allowedProfileIds().isEmpty()
                            || principal.allowedProfileIds().contains(profile.getId()))
                    .toList();
            long visibleEnabled = visibleProfiles.stream().filter(ConnectorProfile::isEnabled).count();

            Predicate<RelayExecutionRecord> activityFilter = record -> isActivityVisibleToPrincipal(record, principal);
            List<RelayExecutionRecord> visibleActivities = activityBuffer.recentFiltered(20, activityFilter);
            int visibleActivityCount = activityBuffer.countFiltered(activityFilter);

            SystemStats scopedStats = new SystemStats(
                    visibleProfiles.size(),
                    visibleEnabled,
                    0L,
                    visibleActivityCount,
                    activityBuffer.capacity(),
                    0L,
                    0L
            );
            return Map.of(
                    WebViewConstants.KEY_STATS, scopedStats,
                    WebViewConstants.KEY_RECENT_ACTIVITY, visibleActivities
            );
        }

        // 管理员控制台会话可见完整全局运行指标与最近活动记录
        SystemStats stats = connectorService.getStats();
        return Map.of(
                WebViewConstants.KEY_STATS, stats,
                WebViewConstants.KEY_RECENT_ACTIVITY, activityBuffer.recent(20)
        );
    }

    private boolean isActivityVisibleToPrincipal(RelayExecutionRecord record, AuthenticatedPrincipal principal) {
        if (record == null || principal == null) {
            return false;
        }
        if (!principal.allowedProfileIds().isEmpty()
                && !principal.allowedProfileIds().contains(record.profileId())) {
            return false;
        }
        ConnectorType type = record.connectorType();
        if (type == null) {
            return false;
        }
        return switch (type) {
            case X -> principal.scopes().contains(ApiKeyScope.RELAY_X);
            case TELEGRAM -> principal.scopes().contains(ApiKeyScope.RELAY_TELEGRAM);
            case SSH -> principal.scopes().contains(ApiKeyScope.RELAY_SSH);
        };
    }
}
