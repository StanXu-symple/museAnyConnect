package com.muse.connect.security;

import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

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
        if (!isTrustedProxyPeer(remoteAddr)) {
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
        if (!isTrustedProxyPeer(remoteAddr)) {
            return false;
        }
        String firstProto = extractFirstHeaderToken(request.getHeader(SecurityConstants.HEADER_X_FORWARDED_PROTO));
        return SecurityConstants.SCHEME_HTTPS.equalsIgnoreCase(firstProto);
    }

    /**
     * 解析当前请求对外公开的基础 URL（不含末尾斜杠）。
     * 当请求经过受信任反向代理或显式开启强制 HTTPS 时，安全还原 https 协议与原始 Host，
     * 避免因 {@code server.forward-headers-strategy=none} 将文档地址降级渲染为 {@code http://}。
     */
    public String resolveBaseUrl(HttpServletRequest request, boolean forceHttps) {
        ServletUriComponentsBuilder builder = ServletUriComponentsBuilder.fromContextPath(request);
        String remoteAddr = normalize(request.getRemoteAddr());
        if (isTrustedProxyPeer(remoteAddr)) {
            String forwardedHost = extractFirstHeaderToken(request.getHeader(SecurityConstants.HEADER_X_FORWARDED_HOST));
            if (StringUtils.hasText(forwardedHost) && forwardedHost.matches(SecurityConstants.SAFE_FORWARDED_HOST_REGEX)) {
                applyHostAndOptionalPort(builder, forwardedHost);
            }
        }
        if (forceHttps || isSecureRequest(request)) {
            builder.scheme(SecurityConstants.SCHEME_HTTPS);
            int currentPort = builder.build().getPort();
            if (currentPort == 80 || currentPort == 443) {
                builder.port(-1);
            }
        }
        return builder.build().toUriString();
    }

    private boolean isTrustedProxyPeer(String remoteAddr) {
        return StringUtils.hasText(remoteAddr)
                && !trustedProxyMatcher.isEmpty()
                && trustedProxyMatcher.matches(remoteAddr);
    }

    private String extractFirstHeaderToken(String headerVal) {
        if (!StringUtils.hasText(headerVal)) {
            return RouteConstants.EMPTY;
        }
        return headerVal.split(SecurityConstants.COMMA)[0].trim();
    }

    private void applyHostAndOptionalPort(ServletUriComponentsBuilder builder, String hostHeader) {
        int lastColon = hostHeader.lastIndexOf(':');
        int ipv6CloseBracket = hostHeader.lastIndexOf(']');
        if (lastColon > 0 && lastColon > ipv6CloseBracket) {
            String hostPart = hostHeader.substring(0, lastColon);
            int port = Integer.parseInt(hostHeader.substring(lastColon + 1));
            builder.host(hostPart).port(port);
        } else {
            builder.host(hostHeader).port(-1);
        }
    }

    private String normalize(String raw) {
        return raw == null ? "" : raw.trim();
    }
}
