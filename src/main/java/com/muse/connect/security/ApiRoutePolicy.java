package com.muse.connect.security;

import com.muse.connect.constant.AiDocConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ApiKeyScope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.UriUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 基于 {@link ApiAccess} 注解与 Spring MVC {@link RequestMappingHandlerMapping} 的声明式 API 路由权限策略引擎。
 * <p>
 * 设计要点：
 * 1) 启动/首次请求时扫描全部 {@code /api/**} 控制器映射（包括已标注与未标注 {@link ApiAccess} 的接口），
 *    并按 Spring 官方 {@link PathPattern#SPECIFICITY_COMPARATOR} 排序，确保字面量路径（如 {@code /api/connectors/export}）
 *    严格优先于模板路径（如 {@code /api/connectors/{id}}），杜绝通配路径遮蔽管理接口；
 * 2) 未标注 {@link ApiAccess} 或标注 {@code adminOnly = true} 的接口一律归类为仅管理员会话访问；
 * 3) 对请求路径执行标准 UTF-8 百分号解码后再匹配，防止通过 {@code %65xport} 等编码变形绕过字面量管理面判定；
 * 4) 任何未匹配到已注册映射的 {@code /api/**} 路径默认按 {@code adminOnly} 拒绝（Default-Deny）。
 */
@Component
public class ApiRoutePolicy {

    private static final PathPatternParser PATTERN_PARSER = PathPatternParser.defaultInstance;

    private final RequestMappingHandlerMapping handlerMapping;
    private volatile List<CompiledRoute> compiledRoutes;

    @Autowired
    public ApiRoutePolicy(@Qualifier(AiDocConstants.HANDLER_MAPPING_BEAN) RequestMappingHandlerMapping handlerMapping) {
        this.handlerMapping = handlerMapping;
    }

    /** 供单元测试直接构造静态路由表使用 */
    static ApiRoutePolicy forRoutes(List<CompiledRoute> precompiledRoutes) {
        return new ApiRoutePolicy(precompiledRoutes);
    }

    private ApiRoutePolicy(List<CompiledRoute> precompiledRoutes) {
        this.handlerMapping = null;
        this.compiledRoutes = sortRoutes(precompiledRoutes);
    }

    /** 解析指定 HTTP 方法与请求路径对应的 API 访问控制要求 */
    public RouteRequirement resolve(String method, String rawPath) {
        if (!StringUtils.hasText(rawPath)) {
            return RouteRequirement.requireAdmin();
        }
        String decodedPath;
        try {
            decodedPath = UriUtils.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return RouteRequirement.requireAdmin();
        }
        if (!decodedPath.startsWith(RouteConstants.API_PREFIX)) {
            return RouteRequirement.requireAdmin();
        }

        String normalizedMethod = method == null ? RouteConstants.EMPTY : method.toUpperCase(Locale.ROOT);
        PathContainer pathContainer = PathContainer.parsePath(decodedPath);

        for (CompiledRoute route : getCompiledRoutes()) {
            if (!route.supportsMethod(normalizedMethod)) {
                continue;
            }
            PathPattern.PathMatchInfo matchInfo = route.pattern().matchAndExtract(pathContainer);
            if (matchInfo == null) {
                continue;
            }
            if (route.adminOnly()) {
                return RouteRequirement.requireAdmin();
            }
            String profileId = null;
            if (StringUtils.hasText(route.profileIdParam())) {
                String extracted = matchInfo.getUriVariables().get(route.profileIdParam());
                if (StringUtils.hasText(extracted)) {
                    profileId = extracted;
                }
            }
            return RouteRequirement.dataPlane(route.scope(), profileId);
        }

        // 未命中任何已声明数据面路由的 /api/** 请求默认按管理面拒绝
        return RouteRequirement.requireAdmin();
    }

    /** 返回已扫描编译的全部 API 路由规则（按特异度排序） */
    public List<CompiledRoute> getCompiledRoutes() {
        List<CompiledRoute> current = compiledRoutes;
        if (current == null) {
            synchronized (this) {
                current = compiledRoutes;
                if (current == null) {
                    current = sortRoutes(scanHandlerMapping());
                    compiledRoutes = current;
                }
            }
        }
        return current;
    }

    private List<CompiledRoute> scanHandlerMapping() {
        List<CompiledRoute> routes = new ArrayList<>();
        if (handlerMapping == null) {
            return routes;
        }

        Map<RequestMappingInfo, HandlerMethod> handlerMethods = handlerMapping.getHandlerMethods();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMethods.entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod handler = entry.getValue();

            Set<String> patterns = extractPatterns(info);
            if (patterns.isEmpty()) {
                continue;
            }

            // 方法级 @ApiAccess 优先于类级 @ApiAccess；两者皆无则默认 adminOnly = true
            ApiAccess access = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), ApiAccess.class);
            if (access == null) {
                access = AnnotatedElementUtils.findMergedAnnotation(handler.getBeanType(), ApiAccess.class);
            }

            boolean adminOnly = (access == null) || access.adminOnly();
            ApiKeyScope scope = adminOnly ? null : access.scope();
            String profileIdParam = adminOnly ? RouteConstants.EMPTY : access.profileIdParam().trim();

            Set<String> methods = extractHttpMethods(info);
            for (String patternText : patterns) {
                if (!patternText.startsWith(RouteConstants.API_PREFIX)) {
                    continue;
                }
                PathPattern compiled = PATTERN_PARSER.parse(patternText);
                routes.add(new CompiledRoute(compiled, methods, adminOnly, scope, profileIdParam));
            }
        }
        return routes;
    }

    private static List<CompiledRoute> sortRoutes(List<CompiledRoute> routes) {
        List<CompiledRoute> sorted = new ArrayList<>(routes);
        sorted.sort(Comparator
                .comparing(CompiledRoute::pattern, PathPattern.SPECIFICITY_COMPARATOR)
                .thenComparing(route -> !route.adminOnly()));
        return List.copyOf(sorted);
    }

    private Set<String> extractPatterns(RequestMappingInfo info) {
        if (info.getPathPatternsCondition() != null && !info.getPathPatternsCondition().getPatternValues().isEmpty()) {
            return info.getPathPatternsCondition().getPatternValues();
        }
        if (info.getPatternsCondition() != null && !info.getPatternsCondition().getPatterns().isEmpty()) {
            return info.getPatternsCondition().getPatterns();
        }
        return Set.of();
    }

    private Set<String> extractHttpMethods(RequestMappingInfo info) {
        Set<RequestMethod> declared = info.getMethodsCondition().getMethods();
        if (declared.isEmpty()) {
            return Set.of();
        }
        Set<String> methods = new LinkedHashSet<>();
        for (RequestMethod rm : declared) {
            methods.add(rm.name());
            // 与 Spring MVC 保持一致：@GetMapping 同时允许 HEAD 探测请求
            if (rm == RequestMethod.GET) {
                methods.add(HttpConstants.METHOD_HEAD);
            }
        }
        return Set.copyOf(methods);
    }

    /** 路由访问控制要求 */
    public record RouteRequirement(boolean adminOnly, ApiKeyScope requiredScope, String targetProfileId) {
        public static RouteRequirement requireAdmin() {
            return new RouteRequirement(true, null, null);
        }

        public static RouteRequirement dataPlane(ApiKeyScope scope, String profileId) {
            return new RouteRequirement(false, scope, profileId);
        }
    }

    /** 启动期扫描并预编译的路由权限规则 */
    public record CompiledRoute(
            PathPattern pattern,
            Set<String> httpMethods,
            boolean adminOnly,
            ApiKeyScope scope,
            String profileIdParam
    ) {
        boolean supportsMethod(String method) {
            return httpMethods.isEmpty() || httpMethods.contains(method);
        }
    }
}
