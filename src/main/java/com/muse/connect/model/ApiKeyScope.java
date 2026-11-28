package com.muse.connect.model;

import com.muse.connect.constant.SecurityConstants;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * API 密钥最小权限范围（Scope）枚举。
 * 仅覆盖数据面中转与只读发现接口；连接器管理与明文导出接口仅允许管理员会话访问。
 */
public enum ApiKeyScope {

    /** 允许调用 X (Twitter) 中转接口（/api/relay/x/**） */
    RELAY_X(SecurityConstants.SCOPE_RELAY_X, SecurityConstants.SCOPE_LABEL_RELAY_X),
    /** 允许调用 Telegram 中转接口（/api/relay/telegram/**） */
    RELAY_TELEGRAM(SecurityConstants.SCOPE_RELAY_TELEGRAM, SecurityConstants.SCOPE_LABEL_RELAY_TELEGRAM),
    /** 允许调用 SSH / SFTP 中转接口（/api/relay/ssh/**） */
    RELAY_SSH(SecurityConstants.SCOPE_RELAY_SSH, SecurityConstants.SCOPE_LABEL_RELAY_SSH),
    /** 允许读取脱敏连接器信息、连通性测试与运行状态 */
    CONNECTORS_READ(SecurityConstants.SCOPE_CONNECTORS_READ, SecurityConstants.SCOPE_LABEL_CONNECTORS_READ),
    /** 允许拉取 AI 可读接口文档（/api/ai/llms.txt 与 /api/ai/catalog） */
    AI_DOCS(SecurityConstants.SCOPE_AI_DOCS, SecurityConstants.SCOPE_LABEL_AI_DOCS);

    private final String code;
    private final String label;

    ApiKeyScope(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    /** 按编码解析 Scope 枚举 */
    public static Optional<ApiKeyScope> fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim();
        return Arrays.stream(values())
                .filter(scope -> scope.code.equalsIgnoreCase(normalized) || scope.name().equalsIgnoreCase(normalized))
                .findFirst();
    }

    /** 返回全部数据面默认权限集合 */
    public static Set<ApiKeyScope> allDataPlaneScopes() {
        return new LinkedHashSet<>(Arrays.asList(values()));
    }

    /** 将逗号分隔的编码字符串反序列化为 Scope 集合 */
    public static Set<ApiKeyScope> parseCsv(String csv) {
        Set<ApiKeyScope> result = new LinkedHashSet<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String token : csv.split(SecurityConstants.LIST_SPLIT_REGEX)) {
            fromCode(token).ifPresent(result::add);
        }
        return result;
    }

    /** 将 Scope 集合序列化为逗号分隔字符串 */
    public static String toCsv(Set<ApiKeyScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return "";
        }
        return scopes.stream()
                .map(ApiKeyScope::getCode)
                .collect(Collectors.joining(SecurityConstants.LIST_JOIN_DELIMITER));
    }
}
