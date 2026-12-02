package com.muse.connect.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muse.connect.aidoc.AiDocService;
import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.WebViewConstants;
import com.muse.connect.model.ApiKeyRecord;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.ClientIpResolver;
import com.muse.connect.service.AdminAuthService;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.CreateApiKeyRequest;
import com.muse.connect.service.ApiKeyService.IssuedApiKey;
import com.muse.connect.service.ApiKeyService.RotatedApiKey;
import com.muse.connect.service.ConnectorException;
import com.muse.connect.service.ConnectorService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.List;

/**
 * Thymeleaf 管理控制台控制器。
 * 负责连接器管理、API 密钥生命周期管理、在线调试台与 AI 文档预览。
 */
@Controller
public class WebConsoleController {

    private final ConnectorService connectorService;
    private final RelayActivityBuffer activityBuffer;
    private final ObjectMapper objectMapper;
    private final AdminAuthService adminAuthService;
    private final ApiKeyService apiKeyService;
    private final ApiSecurityProperties securityProperties;
    private final AiDocService aiDocService;
    private final ClientIpResolver clientIpResolver;

    public WebConsoleController(
            ConnectorService connectorService,
            RelayActivityBuffer activityBuffer,
            ObjectMapper objectMapper,
            AdminAuthService adminAuthService,
            ApiKeyService apiKeyService,
            ApiSecurityProperties securityProperties,
            AiDocService aiDocService,
            ClientIpResolver clientIpResolver
    ) {
        this.connectorService = connectorService;
        this.activityBuffer = activityBuffer;
        this.objectMapper = objectMapper;
        this.adminAuthService = adminAuthService;
        this.apiKeyService = apiKeyService;
        this.securityProperties = securityProperties;
        this.aiDocService = aiDocService;
        this.clientIpResolver = clientIpResolver;
    }

    @GetMapping(RouteConstants.ROOT)
    public String dashboard(Model model) {
        model.addAttribute(WebViewConstants.ATTR_STATS, connectorService.getStats());
        model.addAttribute(WebViewConstants.ATTR_CONNECTORS, connectorService.listMasked());
        model.addAttribute(WebViewConstants.ATTR_ACTIVITIES, activityBuffer.recent(25));
        model.addAttribute(WebViewConstants.ATTR_API_KEY_ENABLED, apiKeyService.hasAnyActiveKey());
        model.addAttribute(WebViewConstants.ATTR_ACTIVE_API_KEY_COUNT, apiKeyService.countActiveKeys());
        return RouteConstants.VIEW_DASHBOARD;
    }

    @GetMapping(RouteConstants.WEB_API_KEYS)
    public String apiKeys(Model model) {
        model.addAttribute(WebViewConstants.ATTR_API_KEYS, apiKeyService.listKeys());
        model.addAttribute(WebViewConstants.ATTR_API_KEY_SCOPES, ApiKeyScope.values());
        model.addAttribute(WebViewConstants.ATTR_CONNECTORS, connectorService.listMasked());
        model.addAttribute(WebViewConstants.ATTR_SECURITY_POLICY, securityProperties);
        model.addAttribute(WebViewConstants.ATTR_ACTIVE_API_KEY_COUNT, apiKeyService.countActiveKeys());
        return RouteConstants.VIEW_API_KEYS;
    }

    @PostMapping(RouteConstants.WEB_API_KEYS_CREATE)
    public String createApiKey(
            @RequestParam(defaultValue = RouteConstants.EMPTY) String name,
            @RequestParam(required = false) List<String> scopes,
            @RequestParam(required = false) List<String> allowedProfileIds,
            @RequestParam(defaultValue = RouteConstants.EMPTY) String allowedCidrs,
            @RequestParam(required = false) Integer rateLimitRpm,
            @RequestParam(required = false) Integer ttlDays,
            RedirectAttributes ra
    ) {
        try {
            IssuedApiKey issued = apiKeyService.createKey(new CreateApiKeyRequest(
                    name, scopes, allowedProfileIds, allowedCidrs, rateLimitRpm, ttlDays
            ));
            ra.addFlashAttribute(WebViewConstants.ATTR_CREATED_PLAIN_KEY, issued.plainKey());
            ra.addFlashAttribute(WebViewConstants.ATTR_CREATED_KEY_NAME, issued.record().getName());
            ra.addFlashAttribute(
                    WebViewConstants.ATTR_MESSAGE,
                    WebViewConstants.MSG_API_KEY_CREATED_FMT.formatted(
                            issued.record().getName(), issued.record().getKeyPrefix()
                    )
            );
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_API_KEYS;
    }

    @PostMapping(RouteConstants.WEB_API_KEYS_ROTATE)
    public String rotateApiKey(
            @PathVariable String id,
            @RequestParam(required = false) Integer graceHours,
            RedirectAttributes ra
    ) {
        try {
            RotatedApiKey rotated = apiKeyService.rotateKey(id, graceHours);
            ra.addFlashAttribute(WebViewConstants.ATTR_CREATED_PLAIN_KEY, rotated.plainKey());
            ra.addFlashAttribute(WebViewConstants.ATTR_CREATED_KEY_NAME, rotated.newRecord().getName());
            String msg = rotated.graceHours() > 0
                    ? WebViewConstants.MSG_API_KEY_ROTATED_FMT.formatted(
                            rotated.newRecord().getName(), rotated.newRecord().getKeyPrefix(), rotated.graceHours())
                    : WebViewConstants.MSG_API_KEY_ROTATED_IMMEDIATE_FMT.formatted(
                            rotated.newRecord().getName(), rotated.newRecord().getKeyPrefix());
            ra.addFlashAttribute(WebViewConstants.ATTR_MESSAGE, msg);
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_API_KEYS;
    }

    @PostMapping(RouteConstants.WEB_API_KEYS_REVOKE)
    public String revokeApiKey(@PathVariable String id, RedirectAttributes ra) {
        try {
            ApiKeyRecord revoked = apiKeyService.revokeKey(id);
            ra.addFlashAttribute(
                    WebViewConstants.ATTR_MESSAGE,
                    WebViewConstants.MSG_API_KEY_REVOKED_FMT.formatted(revoked.getName(), revoked.getKeyPrefix())
            );
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_API_KEYS;
    }

    @PostMapping(RouteConstants.WEB_API_KEYS_DELETE)
    public String deleteApiKey(@PathVariable String id, RedirectAttributes ra) {
        try {
            apiKeyService.deleteKey(id);
            ra.addFlashAttribute(WebViewConstants.ATTR_MESSAGE, WebViewConstants.MSG_API_KEY_DELETED_FMT.formatted(id));
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_API_KEYS;
    }

    @GetMapping(RouteConstants.WEB_CONNECTORS_NEW)
    public String newConnector(
            @RequestParam(defaultValue = RouteConstants.DEFAULT_CONNECTOR_TYPE_X) ConnectorType type,
            Model model
    ) {
        ConnectorProfile profile = new ConnectorProfile();
        profile.setType(type);
        profile.setAuthMode(defaultAuthMode(type));
        profile.setEnabled(true);
        ConnectorConfig cfg = new ConnectorConfig();
        if (type == ConnectorType.SSH) {
            cfg.setPort(22);
            cfg.setStrictHostKeyChecking(true);
        }
        profile.setConfig(cfg);

        populateFormModel(model, profile, false);
        return RouteConstants.VIEW_CONNECTOR_FORM;
    }

    @GetMapping(RouteConstants.WEB_CONNECTORS_EDIT)
    public String editConnector(@PathVariable String id, Model model, RedirectAttributes ra) {
        try {
            ConnectorProfile profile = connectorService.getMasked(id);
            if (profile.getType() == ConnectorType.SSH
                    && profile.getConfig() != null
                    && profile.getConfig().getStrictHostKeyChecking() == null) {
                profile.getConfig().setStrictHostKeyChecking(true);
            }
            populateFormModel(model, profile, true);
            return RouteConstants.VIEW_CONNECTOR_FORM;
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
            return RouteConstants.REDIRECT_ROOT;
        }
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_SAVE)
    public String saveConnector(
            @ModelAttribute(WebViewConstants.ATTR_PROFILE) ConnectorProfile profile,
            @RequestParam(defaultValue = RouteConstants.DEFAULT_FALSE) boolean editing,
            Model model,
            RedirectAttributes ra
    ) {
        try {
            if (!StringUtils.hasText(profile.getName())) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.WEB_CONNECTOR_NAME_REQUIRED);
            }
            ConnectorProfile saved = connectorService.upsert(profile);
            ra.addFlashAttribute(
                    WebViewConstants.ATTR_MESSAGE,
                    WebViewConstants.MSG_CONNECTOR_SAVED_FMT.formatted(saved.getName(), saved.getId())
            );
            return RouteConstants.REDIRECT_ROOT;
        } catch (ConnectorException ex) {
            model.addAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
            populateFormModel(model, profile, editing);
            return RouteConstants.VIEW_CONNECTOR_FORM;
        }
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_TOGGLE)
    public String toggle(@PathVariable String id, RedirectAttributes ra) {
        try {
            boolean enabled = connectorService.toggleEnabled(id);
            String msg = enabled
                    ? WebViewConstants.MSG_CONNECTOR_ENABLED_FMT.formatted(id)
                    : WebViewConstants.MSG_CONNECTOR_DISABLED_FMT.formatted(id);
            ra.addFlashAttribute(WebViewConstants.ATTR_MESSAGE, msg);
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_ROOT;
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_DELETE)
    public String delete(@PathVariable String id, RedirectAttributes ra) {
        try {
            connectorService.delete(id);
            ra.addFlashAttribute(WebViewConstants.ATTR_MESSAGE, WebViewConstants.MSG_CONNECTOR_DELETED_FMT.formatted(id));
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_ROOT;
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_TEST)
    public String test(@PathVariable String id, RedirectAttributes ra) {
        try {
            RelayResponse res = connectorService.testConnection(id);
            if (res.success()) {
                ra.addFlashAttribute(
                        WebViewConstants.ATTR_MESSAGE,
                        WebViewConstants.MSG_TEST_SUCCESS_FMT.formatted(id, res.durationMs(), res.statusCode())
                );
            } else {
                ra.addFlashAttribute(
                        WebViewConstants.ATTR_ERROR,
                        WebViewConstants.MSG_TEST_FAILED_FMT.formatted(id, res.error(), res.statusCode())
                );
            }
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ex.getMessage());
        }
        return RouteConstants.REDIRECT_ROOT;
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_EXPORT)
    public ResponseEntity<?> exportFromConsole() {
        if (!adminAuthService.isAllowRawExport()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, SecurityConstants.VALUE_NO_STORE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RelayResponse.fail(
                            null,
                            null,
                            HttpStatus.FORBIDDEN.value(),
                            0L,
                            ExceptionMessageConstants.WEB_RAW_EXPORT_DISABLED,
                            null
                    ));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, HttpConstants.CONTENT_DISPOSITION_EXPORT_JSON)
                .header(HttpHeaders.CACHE_CONTROL, SecurityConstants.VALUE_NO_STORE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(connectorService.exportAllRaw());
    }

    @PostMapping(RouteConstants.WEB_CONNECTORS_IMPORT)
    public String importJson(@RequestParam(RouteConstants.PARAM_JSON_PAYLOAD) String jsonPayload, RedirectAttributes ra) {
        try {
            List<ConnectorProfile> list = objectMapper.readValue(jsonPayload, new TypeReference<>() {});
            connectorService.importAll(list);
            ra.addFlashAttribute(WebViewConstants.ATTR_MESSAGE, WebViewConstants.MSG_IMPORT_SUCCESS_FMT.formatted(list.size()));
        } catch (ConnectorException ex) {
            ra.addFlashAttribute(WebViewConstants.ATTR_ERROR, ExceptionMessageConstants.WEB_JSON_IMPORT_FAILED_PREFIX + ex.getMessage());
        } catch (Exception ex) {
            ra.addFlashAttribute(
                    WebViewConstants.ATTR_ERROR,
                    ExceptionMessageConstants.WEB_JSON_IMPORT_FAILED_PREFIX + ExceptionMessageConstants.WEB_JSON_IMPORT_INVALID
            );
        }
        return RouteConstants.REDIRECT_ROOT;
    }

    @GetMapping(RouteConstants.WEB_PLAYGROUND)
    public String playground(@RequestParam(required = false) String profileId, Model model) {
        List<ConnectorProfile> connectors = connectorService.listMasked();
        model.addAttribute(WebViewConstants.ATTR_CONNECTORS, connectors);
        model.addAttribute(WebViewConstants.ATTR_SELECTED_PROFILE_ID, profileId);
        model.addAttribute(WebViewConstants.ATTR_API_KEY_ENABLED, apiKeyService.hasAnyActiveKey());
        return RouteConstants.VIEW_PLAYGROUND;
    }

    @GetMapping(RouteConstants.WEB_AI_DOCS)
    public String aiDocs(
            @RequestParam(defaultValue = RouteConstants.DEFAULT_FALSE) boolean onlyActive,
            HttpServletRequest request,
            Model model
    ) {
        String baseUrl = clientIpResolver.resolveBaseUrl(request, adminAuthService.isForceSecureCookie());
        String llmsUrl = baseUrl + RouteConstants.API_AI_LLMS_TXT_FULL
                + (onlyActive ? RouteConstants.QUERY_ONLY_ACTIVE_TRUE : RouteConstants.EMPTY);
        model.addAttribute(WebViewConstants.ATTR_ONLY_ACTIVE, onlyActive);
        model.addAttribute(WebViewConstants.ATTR_LLMS_URL, llmsUrl);
        model.addAttribute(WebViewConstants.ATTR_AI_MARKDOWN, aiDocService.renderMarkdown(baseUrl, onlyActive));
        return RouteConstants.VIEW_AI_DOCS;
    }

    private void populateFormModel(Model model, ConnectorProfile profile, boolean editing) {
        model.addAttribute(WebViewConstants.ATTR_PROFILE, profile);
        model.addAttribute(WebViewConstants.ATTR_EDITING, editing);
        model.addAttribute(WebViewConstants.ATTR_CONNECTOR_TYPES, ConnectorType.values());
        model.addAttribute(WebViewConstants.ATTR_AUTH_MODES, AuthMode.values());
    }

    private AuthMode defaultAuthMode(ConnectorType type) {
        return switch (type) {
            case X -> AuthMode.BEARER_TOKEN;
            case TELEGRAM -> AuthMode.BOT_TOKEN;
            case SSH -> AuthMode.PRIVATE_KEY;
        };
    }
}
