package com.muse.connect.config;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.security.ApiRoutePolicy;
import com.muse.connect.security.ApiRoutePolicy.RouteRequirement;
import com.muse.connect.security.ClientIpResolver;
import com.muse.connect.service.AdminAuthService;
import com.muse.connect.service.AdminAuthService.AdminSession;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.ApiAuthDecision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;

/**
 * 统一安全过滤器，严格隔离以下两类访问通道：
 * 1) Web 控制台与管理面路由（/、/connectors/**、/api-keys/**、/playground、/api/connectors/export 等）：
 *    仅允许管理员会话 Cookie + CSRF 令牌访问；
 * 2) 机器中转数据面路由（/api/relay/**、/api/ai/**、只读 /api/connectors、/api/stats）：
 *    支持托管 API 密钥（X-Muse-Key）最小权限鉴权（含 Scope、Profile 绑定、IP 白名单、防爆破锁定与令牌桶限流），
 *    或已认证管理员会话（写操作须附带 X-CSRF-Token）。
 */
@Component
public class RelayAuthFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = SecurityConstants.HEADER_API_KEY;
    public static final String CSRF_HEADER_NAME = SecurityConstants.HEADER_CSRF_TOKEN;
    public static final String CSRF_PARAM_NAME = SecurityConstants.PARAM_CSRF;
    public static final String SESSION_COOKIE_NAME = SecurityConstants.COOKIE_SESSION;
    public static final String REQUEST_SESSION_ATTR = SecurityConstants.ATTR_ADMIN_SESSION;
    public static final String REQUEST_API_KEY_ATTR = SecurityConstants.ATTR_API_KEY_PRINCIPAL;

    private static final Set<String> SAFE_METHODS = Set.of(
            HttpConstants.METHOD_GET,
            HttpConstants.METHOD_HEAD,
            HttpConstants.METHOD_OPTIONS,
            HttpConstants.METHOD_TRACE
    );

    private final AdminAuthService adminAuthService;
    private final ApiKeyService apiKeyService;
    private final ClientIpResolver clientIpResolver;
    private final ApiRoutePolicy apiRoutePolicy;
    private final ApiSecurityProperties securityProperties;

    public RelayAuthFilter(
            AdminAuthService adminAuthService,
            ApiKeyService apiKeyService,
            ClientIpResolver clientIpResolver,
            ApiRoutePolicy apiRoutePolicy,
            ApiSecurityProperties securityProperties
    ) {
        this.adminAuthService = adminAuthService;
        this.apiKeyService = apiKeyService;
        this.clientIpResolver = clientIpResolver;
        this.apiRoutePolicy = apiRoutePolicy;
        this.securityProperties = securityProperties;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        applySecurityHeaders(request, response);

        String path = request.getRequestURI();
        if (isPublicPath(path)) {
            if (RouteConstants.LOGIN.equals(path)) {
                response.setHeader(HttpHeaders.CACHE_CONTROL, SecurityConstants.VALUE_NO_STORE);
            }
            attachSessionIfPresent(request);
            filterChain.doFilter(request, response);
            return;
        }

        Optional<AdminSession> session = attachSessionIfPresent(request);

        if (path.startsWith(RouteConstants.API_PREFIX)) {
            handleApiRequest(request, response, filterChain, session, path);
            return;
        }

        handleWebConsoleRequest(request, response, filterChain, session);
    }

    private void handleApiRequest(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            Optional<AdminSession> session,
            String path
    ) throws ServletException, IOException {
        boolean adminAuthEnabled = adminAuthService.isEnabled();
        String providedKey = request.getHeader(HEADER_NAME);

        // 只要请求携带了 X-Muse-Key 请求头，就严格走 API Key 鉴权与风控链路，绝不静默降级到管理员会话
        if (providedKey != null) {
            String clientIp = clientIpResolver.resolveClientIp(request);
            RouteRequirement requirement = apiRoutePolicy.resolve(request.getMethod(), path);
            ApiAuthDecision decision = apiKeyService.authenticateAndAuthorize(providedKey, clientIp, requirement);

            if (decision.rateLimit() != null) {
                response.setHeader(SecurityConstants.HEADER_RATE_LIMIT, String.valueOf(decision.rateLimit().limitRpm()));
                response.setHeader(SecurityConstants.HEADER_RATE_LIMIT_REMAINING, String.valueOf(decision.rateLimit().remaining()));
            }
            if (!decision.allowed()) {
                if (decision.retryAfterSeconds() > 0) {
                    response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
                }
                writeJsonError(response, decision.httpStatus(), decision.errorMessage());
                return;
            }

            request.setAttribute(REQUEST_API_KEY_ATTR, decision.principal());
            filterChain.doFilter(request, response);
            return;
        }

        // 未携带 API Key 时，若具备有效管理员会话，则校验写操作 CSRF 后放行（允许访问全部管理与调试接口）
        if (adminAuthEnabled && session.isPresent()) {
            if (!isSafeMethod(request.getMethod())) {
                String csrf = request.getHeader(CSRF_HEADER_NAME);
                if (!adminAuthService.verifyCsrf(session.get(), csrf)) {
                    writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, ExceptionMessageConstants.AUTH_INVALID_CSRF_HEADER);
                    return;
                }
            }
            filterChain.doFilter(request, response);
            return;
        }

        String msg = apiKeyService.hasAnyActiveKey()
                ? ExceptionMessageConstants.AUTH_INVALID_API_KEY
                : ExceptionMessageConstants.AUTH_REQUIRED;
        writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, msg);
    }

    private void handleWebConsoleRequest(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            Optional<AdminSession> session
    ) throws ServletException, IOException {
        if (!adminAuthService.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        if (session.isEmpty()) {
            if (extractSessionCookie(request).isPresent()) {
                clearSessionCookie(request, response, clientIpResolver.isSecureRequest(request));
            }
            String redirectTarget = RouteConstants.LOGIN;
            if (HttpConstants.METHOD_GET.equalsIgnoreCase(request.getMethod())) {
                String requested = buildRequestedPath(request);
                if (isSafeRedirectTarget(requested) && !RouteConstants.ROOT.equals(requested)) {
                    redirectTarget = RouteConstants.LOGIN_NEXT_PREFIX + URLEncoder.encode(requested, StandardCharsets.UTF_8);
                }
            }
            response.sendRedirect(redirectTarget);
            return;
        }

        if (!isSafeMethod(request.getMethod())) {
            String csrf = request.getHeader(CSRF_HEADER_NAME);
            if (!StringUtils.hasText(csrf)) {
                csrf = request.getParameter(CSRF_PARAM_NAME);
            }
            if (!adminAuthService.verifyCsrf(session.get(), csrf)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, ExceptionMessageConstants.AUTH_INVALID_CSRF_TOKEN);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private Optional<AdminSession> attachSessionIfPresent(HttpServletRequest request) {
        if (!adminAuthService.isEnabled()) {
            return Optional.empty();
        }
        Optional<String> cookieVal = extractSessionCookie(request);
        if (cookieVal.isEmpty()) {
            return Optional.empty();
        }
        Optional<AdminSession> session = adminAuthService.resolveSession(cookieVal.get());
        session.ifPresent(s -> request.setAttribute(REQUEST_SESSION_ATTR, s));
        return session;
    }

    private boolean isPublicPath(String path) {
        return RouteConstants.LOGIN.equals(path)
                || RouteConstants.HEALTH.equals(path)
                || RouteConstants.FAVICON.equals(path)
                || path.startsWith(RouteConstants.CSS_PREFIX);
    }

    private boolean isSafeMethod(String method) {
        return method != null && SAFE_METHODS.contains(method.toUpperCase());
    }

    private String buildRequestedPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String query = request.getQueryString();
        return StringUtils.hasText(query) ? uri + RouteConstants.QUERY_PREFIX + query : uri;
    }

    public static boolean isSafeRedirectTarget(String target) {
        return StringUtils.hasText(target)
                && target.startsWith(RouteConstants.ROOT)
                && !target.startsWith(RouteConstants.UNSAFE_REDIRECT_DOUBLE_SLASH)
                && !target.startsWith(RouteConstants.UNSAFE_REDIRECT_BACKSLASH)
                && !target.contains(RouteConstants.CHAR_CR)
                && !target.contains(RouteConstants.CHAR_LF)
                && !target.startsWith(RouteConstants.LOGIN);
    }

    public static Optional<String> extractSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        for (Cookie cookie : cookies) {
            if (SESSION_COOKIE_NAME.equals(cookie.getName()) && StringUtils.hasText(cookie.getValue())) {
                return Optional.of(cookie.getValue().trim());
            }
        }
        return Optional.empty();
    }

    public static void clearSessionCookie(HttpServletRequest request, HttpServletResponse response) {
        clearSessionCookie(request, response, request.isSecure());
    }

    public static void clearSessionCookie(HttpServletRequest request, HttpServletResponse response, boolean secure) {
        ResponseCookie cleared = ResponseCookie.from(SESSION_COOKIE_NAME, RouteConstants.EMPTY)
                .httpOnly(true)
                .secure(secure)
                .path(RouteConstants.ROOT)
                .sameSite(SecurityConstants.COOKIE_SAME_SITE_LAX)
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
    }

    private void applySecurityHeaders(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(SecurityConstants.HEADER_CONTENT_TYPE_OPTIONS, SecurityConstants.VALUE_NOSNIFF);
        response.setHeader(SecurityConstants.HEADER_FRAME_OPTIONS, SecurityConstants.VALUE_DENY);
        response.setHeader(SecurityConstants.HEADER_REFERRER_POLICY, SecurityConstants.VALUE_SAME_ORIGIN);
        String cspValue = securityProperties.isAllowCloudflareInsights()
                ? SecurityConstants.VALUE_CSP
                : SecurityConstants.VALUE_CSP_STRICT;
        response.setHeader(SecurityConstants.HEADER_CSP, cspValue);
        if (adminAuthService.isForceSecureCookie() || clientIpResolver.isSecureRequest(request)) {
            response.setHeader(SecurityConstants.HEADER_HSTS, SecurityConstants.VALUE_HSTS);
        }
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String escaped = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.getWriter().write(SecurityConstants.FILTER_JSON_ERROR_FMT.formatted(status, escaped));
    }
}
