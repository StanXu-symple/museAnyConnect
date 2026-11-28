package com.muse.connect.security;

import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.constant.SecurityConstants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 抗伪造客户端真实 IP 与协议解析器。
 * 仅当直连 TCP 对端地址命中 {@code muse.security.trusted-proxies} 时，才采信 {@code X-Forwarded-For}
 * （采用从右向左跳过受信任代理的标准防伪造算法）与 {@code X-Forwarded-Proto}，防止外部直连伪造转发头绕过风控。
 */
@Component
public class ClientIpResolver {

    private final CidrMatcher trustedProxyMatcher;

    public ClientIpResolver(ApiSecurityProperties securityProperties) {
        this.trustedProxyMatcher = CidrMatcher.parse(securityProperties.getTrustedProxies());
    }

    /** 解析请求的真实客户端 IP */
    public String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = normalize(request.getRemoteAddr());
        if (!StringUtils.hasText(remoteAddr)) {
            return SecurityConstants.UNKNOWN_CLIENT_IP;
        }
        if (trustedProxyMatcher.isEmpty() || !trustedProxyMatcher.matches(remoteAddr)) {
            return remoteAddr;
        }

        String xff = request.getHeader(SecurityConstants.HEADER_X_FORWARDED_FOR);
        if (!StringUtils.hasText(xff)) {
            return remoteAddr;
        }

        // 从右向左跳过受信任代理节点，取第一个不受信任的外部来源 IP
        String[] hops = xff.split(SecurityConstants.COMMA);
        for (int i = hops.length - 1; i >= 0; i--) {
            String candidate = normalize(hops[i]);
            if (!StringUtils.hasText(candidate)) {
                continue;
            }
            if (!trustedProxyMatcher.matches(candidate)) {
                return candidate;
            }
        }
        return remoteAddr;
    }

    /** 判断当前请求是否为 HTTPS（受信任代理转发场景支持识别 X-Forwarded-Proto） */
    public boolean isSecureRequest(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String remoteAddr = normalize(request.getRemoteAddr());
        if (trustedProxyMatcher.isEmpty() || !trustedProxyMatcher.matches(remoteAddr)) {
            return false;
        }
        String proto = request.getHeader(SecurityConstants.HEADER_X_FORWARDED_PROTO);
        if (!StringUtils.hasText(proto)) {
            return false;
        }
        String firstProto = proto.split(SecurityConstants.COMMA)[0].trim();
        return SecurityConstants.SCHEME_HTTPS.equalsIgnoreCase(firstProto);
    }

    private String normalize(String raw) {
        return raw == null ? "" : raw.trim();
    }
}
