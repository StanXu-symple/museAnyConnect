package com.muse.connect.controller;

import com.muse.connect.aidoc.AiDocService;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.security.ApiAccess;
import com.muse.connect.security.ClientIpResolver;
import com.muse.connect.service.AdminAuthService;
import com.muse.connect.service.ApiKeyService.AuthenticatedPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;

/**
 * 对外暴露基于 {@code @AiApiGroup} / {@code @AiEndpoint} 注解与当前已启用连接器配置动态生成的 AI 可读接口文档。
 * 该控制器位于 {@code /api/**} 路径下，受 {@code RelayAuthFilter} 统一鉴权保护。
 */
@RestController
@RequestMapping(RouteConstants.API_AI_BASE)
@ApiAccess(scope = ApiKeyScope.AI_DOCS)
public class AiDocController {

    private static final MediaType TEXT_MARKDOWN_UTF8 = MediaType.parseMediaType(HttpConstants.MIME_TEXT_MARKDOWN_UTF8);

    private final AiDocService aiDocService;
    private final ClientIpResolver clientIpResolver;
    private final AdminAuthService adminAuthService;

    public AiDocController(
            AiDocService aiDocService,
            ClientIpResolver clientIpResolver,
            AdminAuthService adminAuthService
    ) {
        this.aiDocService = aiDocService;
        this.clientIpResolver = clientIpResolver;
        this.adminAuthService = adminAuthService;
    }

    @GetMapping(value = RouteConstants.AI_LLMS_TXT, produces = HttpConstants.MIME_TEXT_MARKDOWN_UTF8)
    public ResponseEntity<String> llmsTxt(
            @RequestParam(defaultValue = RouteConstants.DEFAULT_FALSE) boolean onlyActive,
            HttpServletRequest request
    ) {
        String baseUrl = clientIpResolver.resolveBaseUrl(request, adminAuthService.isForceSecureCookie());
        String markdown = aiDocService.renderMarkdown(baseUrl, onlyActive, resolveAllowedProfiles(request));
        return ResponseEntity.ok()
                .contentType(TEXT_MARKDOWN_UTF8)
                .body(markdown);
    }

    @GetMapping(value = RouteConstants.AI_CATALOG, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> catalog(
            @RequestParam(defaultValue = RouteConstants.DEFAULT_FALSE) boolean onlyActive,
            HttpServletRequest request
    ) {
        String baseUrl = clientIpResolver.resolveBaseUrl(request, adminAuthService.isForceSecureCookie());
        return aiDocService.buildCatalog(baseUrl, onlyActive, resolveAllowedProfiles(request));
    }

    private Set<String> resolveAllowedProfiles(HttpServletRequest request) {
        if (request.getAttribute(RelayAuthFilter.REQUEST_API_KEY_ATTR) instanceof AuthenticatedPrincipal principal) {
            return principal.allowedProfileIds();
        }
        return Set.of();
    }
}
