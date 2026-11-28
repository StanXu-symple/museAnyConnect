package com.muse.connect.security;

import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.security.ApiRoutePolicy.RouteRequirement;
import com.muse.connect.security.IpFailureLockoutGuard.LockoutOutcome;
import com.muse.connect.security.TokenBucketRateLimiter.RateLimitDecision;
import com.muse.connect.service.ConnectorException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Duration;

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
    void classifiesAdminOnlyAndDataPlaneApiRoutesStrictly() {
        // 高危管理面路由一律标记为仅限管理员
        assertThat(ApiRoutePolicy.resolve("GET", "/api/connectors/export").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("POST", "/api/connectors/import").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("POST", "/api/connectors").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("DELETE", "/api/connectors/ssh-1").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("POST", "/api/connectors/ssh-1/toggle").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("POST", "/api/connectors/telegram/auth/start").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("GET", "/api/keys").adminOnly()).isTrue();
        assertThat(ApiRoutePolicy.resolve("GET", "/api/unknown/route").adminOnly()).isTrue();

        // 数据面与只读发现路由精准映射 Scope 与 Profile ID
        RouteRequirement xReq = ApiRoutePolicy.resolve("POST", "/api/relay/x/x-main/tweet");
        assertThat(xReq.adminOnly()).isFalse();
        assertThat(xReq.requiredScope()).isEqualTo(ApiKeyScope.RELAY_X);
        assertThat(xReq.targetProfileId()).isEqualTo("x-main");

        RouteRequirement tgReq = ApiRoutePolicy.resolve("GET", "/api/relay/telegram/tg-bot/dialogs");
        assertThat(tgReq.adminOnly()).isFalse();
        assertThat(tgReq.requiredScope()).isEqualTo(ApiKeyScope.RELAY_TELEGRAM);
        assertThat(tgReq.targetProfileId()).isEqualTo("tg-bot");

        RouteRequirement sshReq = ApiRoutePolicy.resolve("POST", "/api/relay/ssh/prod-box/exec");
        assertThat(sshReq.adminOnly()).isFalse();
        assertThat(sshReq.requiredScope()).isEqualTo(ApiKeyScope.RELAY_SSH);
        assertThat(sshReq.targetProfileId()).isEqualTo("prod-box");

        RouteRequirement aiReq = ApiRoutePolicy.resolve("GET", "/api/ai/llms.txt");
        assertThat(aiReq.adminOnly()).isFalse();
        assertThat(aiReq.requiredScope()).isEqualTo(ApiKeyScope.AI_DOCS);

        RouteRequirement listReq = ApiRoutePolicy.resolve("GET", "/api/connectors");
        assertThat(listReq.adminOnly()).isFalse();
        assertThat(listReq.requiredScope()).isEqualTo(ApiKeyScope.CONNECTORS_READ);
        assertThat(listReq.targetProfileId()).isNull();

        RouteRequirement testReq = ApiRoutePolicy.resolve("POST", "/api/connectors/x-main/test");
        assertThat(testReq.adminOnly()).isFalse();
        assertThat(testReq.requiredScope()).isEqualTo(ApiKeyScope.CONNECTORS_READ);
        assertThat(testReq.targetProfileId()).isEqualTo("x-main");
    }
}
