package com.muse.connect.security;

import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ApiKeyScope;

import java.util.Locale;

/**
 * API 路由权限分类器（采用对 API Key 默认拒绝策略）。
 * 将 {@code /api/**} 严格划分为：
 * 1) 管理面接口（连接器增删改、明文导出、批量导入、Telegram 交互登录、密钥管理）：仅允许管理员会话 + CSRF 访问；
 * 2) 数据面接口（中转调用、只读发现、连通性测试、AI 文档）：允许具备对应 Scope 与 Profile 权限的 API Key 访问。
 */
public final class ApiRoutePolicy {

    private ApiRoutePolicy() {
    }

    /** 解析 API 请求的访问控制策略 */
    public static RouteRequirement resolve(String method, String path) {
        if (path == null || !path.startsWith(RouteConstants.API_PREFIX)) {
            return RouteRequirement.requireAdmin();
        }
        String normalizedMethod = method == null ? "" : method.toUpperCase(Locale.ROOT);

        // 1. 显式锁定高危管理面端点（防止未来路由调整时误放行）
        if (RouteConstants.API_CONNECTOR_EXPORT_FULL.equals(path)
                || RouteConstants.API_CONNECTOR_IMPORT_FULL.equals(path)
                || path.startsWith(RouteConstants.API_TELEGRAM_AUTH_PREFIX)
                || path.startsWith(RouteConstants.API_KEYS_PREFIX)) {
            return RouteRequirement.requireAdmin();
        }

        // 2. X / Telegram / SSH 中转数据面接口
        if (path.startsWith(RouteConstants.API_RELAY_X_PREFIX)) {
            return RouteRequirement.dataPlane(
                    ApiKeyScope.RELAY_X,
                    extractPathSegment(path, RouteConstants.API_RELAY_X_PREFIX)
            );
        }
        if (path.startsWith(RouteConstants.API_RELAY_TELEGRAM_PREFIX)) {
            return RouteRequirement.dataPlane(
                    ApiKeyScope.RELAY_TELEGRAM,
                    extractPathSegment(path, RouteConstants.API_RELAY_TELEGRAM_PREFIX)
            );
        }
        if (path.startsWith(RouteConstants.API_RELAY_SSH_PREFIX)) {
            return RouteRequirement.dataPlane(
                    ApiKeyScope.RELAY_SSH,
                    extractPathSegment(path, RouteConstants.API_RELAY_SSH_PREFIX)
            );
        }

        // 3. AI 可读文档接口（只读 GET）
        if (path.startsWith(RouteConstants.API_AI_PREFIX) && isReadMethod(normalizedMethod)) {
            return RouteRequirement.dataPlane(ApiKeyScope.AI_DOCS, null);
        }

        // 4. 运行状态统计（只读 GET）
        if (RouteConstants.API_STATS_FULL.equals(path) && isReadMethod(normalizedMethod)) {
            return RouteRequirement.dataPlane(ApiKeyScope.CONNECTORS_READ, null);
        }

        // 5. 连接器只读发现与连通性测试（仅允许 GET /api/connectors、GET /api/connectors/{id}、POST /api/connectors/{id}/test）
        if (RouteConstants.API_CONNECTORS_FULL.equals(path)) {
            return isReadMethod(normalizedMethod)
                    ? RouteRequirement.dataPlane(ApiKeyScope.CONNECTORS_READ, null)
                    : RouteRequirement.requireAdmin();
        }
        if (path.startsWith(RouteConstants.API_CONNECTORS_PREFIX)) {
            String remainder = path.substring(RouteConstants.API_CONNECTORS_PREFIX.length());
            // 单段路径 GET /api/connectors/{id}（已排除 /export、/import）
            if (!remainder.isEmpty() && !remainder.contains(RouteConstants.ROOT) && isReadMethod(normalizedMethod)) {
                return RouteRequirement.dataPlane(ApiKeyScope.CONNECTORS_READ, remainder);
            }
            // POST /api/connectors/{id}/test
            if (HttpConstants.METHOD_POST.equals(normalizedMethod) && remainder.endsWith(RouteConstants.SUFFIX_TEST)) {
                String profileId = remainder.substring(0, remainder.length() - RouteConstants.SUFFIX_TEST.length());
                if (!profileId.isEmpty() && !profileId.contains(RouteConstants.ROOT)) {
                    return RouteRequirement.dataPlane(ApiKeyScope.CONNECTORS_READ, profileId);
                }
            }
            return RouteRequirement.requireAdmin();
        }

        // 6. 其他未显式声明的 /api/** 路径默认仅允许管理员会话访问
        return RouteRequirement.requireAdmin();
    }

    private static boolean isReadMethod(String method) {
        return HttpConstants.METHOD_GET.equals(method) || HttpConstants.METHOD_HEAD.equals(method);
    }

    private static String extractPathSegment(String path, String prefix) {
        String remainder = path.substring(prefix.length());
        if (remainder.isEmpty()) {
            return null;
        }
        int slashIdx = remainder.indexOf('/');
        String segment = slashIdx >= 0 ? remainder.substring(0, slashIdx) : remainder;
        return segment.isEmpty() ? null : segment;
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
}
