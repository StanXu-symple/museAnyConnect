package com.muse.connect.security;

import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.security.ApiRoutePolicy.CompiledRoute;
import com.muse.connect.security.ApiRoutePolicy.RouteRequirement;
import com.muse.connect.security.IpFailureLockoutGuard.LockoutOutcome;
import com.muse.connect.security.TokenBucketRateLimiter.RateLimitDecision;
import com.muse.connect.service.ConnectorException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.util.pattern.PathPatternParser;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 纯 JDK 安全组件（CIDR 匹配器、抗伪造 IP 解析、令牌桶限流、防爆破锁定与路由策略）单元测试。
 */
class SecurityGuardsUnitTest {

    @Test
    void matchesIpv4Ipv6CidrAndMappedIpv4AndRejectsInvalidRules() {
        CidrMatcher matcher = CidrMatcher.parse("127.0.0.1/32, 100.64.0.0/10, 192.168.1.50, ::1/128, 2001:db8::/32");

        assertThat(matcher.matches("127.0.0.1")).isTrue();
        assertThat(matcher.matches("::ffff:127.0.0.1")).isTrue();
        assertThat(matcher.matches("100.100.12.34")).isTrue();
        assertThat(matcher.matches("192.168.1.50")).isTrue();
        assertThat(matcher.matches("192.168.1.51")).isFalse();
        assertThat(matcher.matches("::1")).isTrue();
        assertThat(matcher.matches("2001:db8:abcd::1")).isTrue();
        assertThat(matcher.matches("2001:db9::1")).isFalse();

        // 拒绝非法掩码与域名输入
        assertThatThrownBy(() -> CidrMatcher.parse("10.0.0.0/33"))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> CidrMatcher.parse("evil.example.com/24"))
                .isInstanceOf(ConnectorException.class);
    }

    @Test
    void ignoresSpoofedForwardedHeadersUnlessPeerMatchesTrustedProxy() {
        ApiSecurityProperties noProxyProps = new ApiSecurityProperties();
        ClientIpResolver directResolver = new ClientIpResolver(noProxyProps);

        MockHttpServletRequest spoofedReq = new MockHttpServletRequest();
        spoofedReq.setRemoteAddr("198.51.100.77");
        spoofedReq.addHeader("X-Forwarded-For", "127.0.0.1");
        spoofedReq.addHeader("X-Forwarded-Proto", "https");

        assertThat(directResolver.resolveClientIp(spoofedReq)).isEqualTo("198.51.100.77");
        assertThat(directResolver.isSecureRequest(spoofedReq)).isFalse();

        ApiSecurityProperties proxyProps = new ApiSecurityProperties();
        proxyProps.setTrustedProxies("10.0.0.0/8, 127.0.0.1/32");
        ClientIpResolver proxyResolver = new ClientIpResolver(proxyProps);

        MockHttpServletRequest proxiedReq = new MockHttpServletRequest();
        proxiedReq.setRemoteAddr("10.0.0.2");
        // 攻击者预先注入了伪造 IP 1.2.3.4，真实客户端为 203.0.113.9，经过内部代理 10.0.0.5 再到达 10.0.0.2
        proxiedReq.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9, 10.0.0.5");
        proxiedReq.addHeader("X-Forwarded-Proto", "https");

        assertThat(proxyResolver.resolveClientIp(proxiedReq)).isEqualTo("203.0.113.9");
        assertThat(proxyResolver.isSecureRequest(proxiedReq)).isTrue();

        // 验证反向代理域名场景下的对外基础地址解析：直连伪造转发头被忽略，受信任反代还原 https://域名
        spoofedReq.setScheme("http");
        spoofedReq.setServerName("127.0.0.1");
        spoofedReq.setServerPort(8080);
        spoofedReq.addHeader("X-Forwarded-Host", "evil.example.com");
        assertThat(directResolver.resolveBaseUrl(spoofedReq, false)).isEqualTo("http://127.0.0.1:8080");

        proxiedReq.setScheme("http");
        proxiedReq.setServerName("127.0.0.1");
        proxiedReq.setServerPort(18080);
        proxiedReq.addHeader("X-Forwarded-Host", "muse.stantech.us.ci");
        assertThat(proxyResolver.resolveBaseUrl(proxiedReq, false)).isEqualTo("https://muse.stantech.us.ci");

        // Nginx 仅透传 Host 头且启用 forceHttps 时，自动升级协议并剥离默认 80 端口
        MockHttpServletRequest hostOnlyProxyReq = new MockHttpServletRequest();
        hostOnlyProxyReq.setRemoteAddr("172.17.0.1");
        hostOnlyProxyReq.setScheme("http");
        hostOnlyProxyReq.setServerName("muse.stantech.us.ci");
        hostOnlyProxyReq.setServerPort(80);
        assertThat(directResolver.resolveBaseUrl(hostOnlyProxyReq, true)).isEqualTo("https://muse.stantech.us.ci");
    }

    @Test
    void enforcesTokenBucketBurstAndIndependentBuckets() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter();

        RateLimitDecision first = limiter.tryConsume("key:k1", 60, 2);
        RateLimitDecision second = limiter.tryConsume("key:k1", 60, 2);
        RateLimitDecision third = limiter.tryConsume("key:k1", 60, 2);

        assertThat(first.allowed()).isTrue();
        assertThat(second.allowed()).isTrue();
        assertThat(third.allowed()).isFalse();
        assertThat(third.retryAfterSeconds()).isGreaterThanOrEqualTo(1L);

        // 其他桶不受影响
        assertThat(limiter.tryConsume("key:k2", 60, 2).allowed()).isTrue();
    }

    @Test
    void enforcesFailureLockoutAndResetsOnSuccess() {
        IpFailureLockoutGuard guard = new IpFailureLockoutGuard(3, Duration.ofMinutes(10));

        assertThat(guard.recordFailure("203.0.113.1").locked()).isFalse();
        assertThat(guard.recordFailure("203.0.113.1").locked()).isFalse();
        LockoutOutcome third = guard.recordFailure("203.0.113.1");
        assertThat(third.locked()).isTrue();
        assertThat(third.retryAfterSeconds()).isPositive();
        assertThat(guard.getLockoutRemainingSeconds("203.0.113.1")).isPositive();

        // 成功后清除计数
        guard.reset("203.0.113.1");
        assertThat(guard.getLockoutRemainingSeconds("203.0.113.1")).isZero();
    }

    @Test
    void ranksLiteralAdminRoutesAheadOfTemplateRoutesAndPreventsEncodingBypass() {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        // 故意先放入模板路径再放入字面量管理路径，验证 ApiRoutePolicy 会按特异度自动排序
        ApiRoutePolicy policy = ApiRoutePolicy.forRoutes(List.of(
                new CompiledRoute(parser.parse("/api/connectors/{id}"), Set.of("GET", "HEAD"), false, ApiKeyScope.CONNECTORS_READ, "id"),
                new CompiledRoute(parser.parse("/api/connectors/export"), Set.of("GET", "HEAD"), true, null, ""),
                new CompiledRoute(parser.parse("/api/relay/x/{profileId}/tweet"), Set.of("POST"), false, ApiKeyScope.RELAY_X, "profileId")
        ));

        // 字面量 /api/connectors/export 及其 URL 编码变形 /api/connectors/%65xport 均必须命中 adminOnly
        assertThat(policy.resolve("GET", "/api/connectors/export").adminOnly()).isTrue();
        assertThat(policy.resolve("GET", "/api/connectors/%65xport").adminOnly()).isTrue();
        assertThat(policy.resolve("GET", "/api/connectors/%ZZbad").adminOnly()).isTrue();

        // 合法连接器 ID 命中模板数据面路由并提取 profileId
        RouteRequirement getProfile = policy.resolve("GET", "/api/connectors/x-main");
        assertThat(getProfile.adminOnly()).isFalse();
        assertThat(getProfile.requiredScope()).isEqualTo(ApiKeyScope.CONNECTORS_READ);
        assertThat(getProfile.targetProfileId()).isEqualTo("x-main");

        // 中转路由正确提取 profileId
        RouteRequirement tweetReq = policy.resolve("POST", "/api/relay/x/x-main/tweet");
        assertThat(tweetReq.adminOnly()).isFalse();
        assertThat(tweetReq.requiredScope()).isEqualTo(ApiKeyScope.RELAY_X);
        assertThat(tweetReq.targetProfileId()).isEqualTo("x-main");

        // 未注册的方法或路径默认拒绝（adminOnly）
        assertThat(policy.resolve("DELETE", "/api/connectors/x-main").adminOnly()).isTrue();
        assertThat(policy.resolve("GET", "/api/unknown/route").adminOnly()).isTrue();
    }
}
