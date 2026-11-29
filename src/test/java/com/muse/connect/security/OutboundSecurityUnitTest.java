package com.muse.connect.security;

import com.muse.connect.config.AppProperties;
import com.muse.connect.config.HttpClientFactory;
import com.muse.connect.constant.TelegramRelayConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.service.ConnectorException;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 出站安全策略单元测试：覆盖 IP 归类校验、DNS Rebinding 防护、官方 HTTPS 强约束与本机 127.0.0.1 侧车钉死规则。
 */
class OutboundSecurityUnitTest {

    @Test
    void safeIpValidatorBlocksPrivateLoopbackMetadataAndMappedIpv6() throws Exception {
        // 允许严格公网 IPv4 / IPv6
        assertThat(SafeIpValidator.isPublicRoutable(InetAddress.getByName("1.1.1.1"))).isTrue();
        assertThat(SafeIpValidator.isPublicRoutable(InetAddress.getByName("104.244.42.1"))).isTrue();
        assertThat(SafeIpValidator.isPublicRoutable(InetAddress.getByName("149.154.167.220"))).isTrue();
        assertThat(SafeIpValidator.isPublicRoutable(InetAddress.getByName("2606:4700::1"))).isTrue();

        // 拦截私网、回环、链路本地/云元数据、CGNAT、未指定与多播段
        String[] blocked = {
                "127.0.0.1", "127.0.0.2", "10.0.0.1", "172.16.0.1", "172.31.255.254",
                "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1",
                "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1"
        };
        for (String ip : blocked) {
            assertThat(SafeIpValidator.isPublicRoutable(InetAddress.getByName(ip)))
                    .as("预期拦截非公网地址: %s", ip)
                    .isFalse();
        }

        // IPv4-mapped IPv6（::ffff:169.254.169.254、::ffff:127.0.0.1）必须按底层 IPv4 拦截
        InetAddress mappedMeta = InetAddress.getByAddress(new byte[]{
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff,
                (byte) 169, (byte) 254, (byte) 169, (byte) 254
        });
        assertThat(SafeIpValidator.isPublicRoutable(mappedMeta)).isFalse();
        assertThat(SafeIpValidator.isCloudMetadataOrLinkLocal(mappedMeta)).isTrue();

        // 校验精确 127.0.0.1 与云元数据主机名
        assertThat(SafeIpValidator.isExactIpv4Loopback(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(SafeIpValidator.isExactIpv4Loopback(InetAddress.getByName("127.0.0.2"))).isFalse();
        assertThat(SafeIpValidator.isCloudMetadataHostname("metadata.google.internal")).isTrue();
        assertThat(SafeIpValidator.isCloudMetadataHostname("metadata.goog.")).isTrue();
        assertThat(SafeIpValidator.isCloudMetadataHostname("api.x.com")).isFalse();
    }

    @Test
    void safeDnsResolverPreventsDnsRebindingInPublicModeAndPinsLoopbackInBridgeMode() throws Exception {
        // 1. 模拟 DNS Rebinding：域名同时返回公网 IP 与 169.254.169.254，必须整次拒绝
        DnsResolver rebindingDelegate = stubDns(Map.of(
                "rebind.example", new InetAddress[]{
                        InetAddress.getByName("1.1.1.1"),
                        InetAddress.getByName("169.254.169.254")
                },
                "loopback-rebind.example", new InetAddress[]{
                        InetAddress.getByName("127.0.0.1")
                },
                "api.x.com", new InetAddress[]{
                        InetAddress.getByName("104.244.42.1"),
                        InetAddress.getByName("104.244.42.65")
                }
        ));
        SafeDnsResolver publicResolver = new SafeDnsResolver(
                SafeDnsResolver.Mode.PUBLIC_OFFICIAL, rebindingDelegate, () -> false
        );

        assertThat(publicResolver.resolve("api.x.com")).hasSize(2);
        assertThatThrownBy(() -> publicResolver.resolve("rebind.example"))
                .isInstanceOf(UnknownHostException.class)
                .hasMessageContaining("169.254.169.254");
        assertThatThrownBy(() -> publicResolver.resolve("loopback-rebind.example"))
                .isInstanceOf(UnknownHostException.class)
                .hasMessageContaining("127.0.0.1");
        assertThatThrownBy(() -> publicResolver.resolve("metadata.google.internal"))
                .isInstanceOf(UnknownHostException.class);

        // 2. 侧车模式仅接受字面量 127.0.0.1，拒绝 localhost、127.0.0.2 与任何外域/元数据地址
        SafeDnsResolver bridgeResolver = new SafeDnsResolver(
                SafeDnsResolver.Mode.LOOPBACK_PINNED, rebindingDelegate, () -> false
        );
        InetAddress[] pinned = bridgeResolver.resolve("127.0.0.1");
        assertThat(pinned).hasSize(1);
        assertThat(pinned[0].getHostAddress()).isEqualTo("127.0.0.1");

        for (String badHost : new String[]{"localhost", "127.0.0.2", "::1", "169.254.169.254", "evil.example"}) {
            assertThatThrownBy(() -> bridgeResolver.resolve(badHost))
                    .isInstanceOf(UnknownHostException.class);
        }
    }

    @Test
    void outboundTargetPolicyEnforcesOfficialHttpsAndRejectsCustomBaseUrlsAndInjections() {
        AppProperties props = new AppProperties();
        OutboundTargetPolicy policy = new OutboundTargetPolicy(props);

        // X 官方端点锁定
        assertThat(policy.resolveXBaseUri(AuthMode.BEARER_TOKEN)).isEqualTo(URI.create("https://api.x.com"));
        assertThat(policy.resolveXBaseUri(AuthMode.OAUTH1A)).isEqualTo(URI.create("https://api.x.com"));
        assertThat(policy.resolveXBaseUri(AuthMode.COOKIE_AUTH)).isEqualTo(URI.create("https://x.com"));

        // 配置校验：留空或严格官方地址放行，第三方/HTTP/私网地址拒绝
        ConnectorConfig okX = new ConnectorConfig();
        policy.validateConnectorConfig(ConnectorType.X, AuthMode.BEARER_TOKEN, okX);
        okX.setApiBaseUrl("https://api.x.com/");
        policy.validateConnectorConfig(ConnectorType.X, AuthMode.BEARER_TOKEN, okX);

        ConnectorConfig badX = new ConnectorConfig();
        badX.setApiBaseUrl("http://169.254.169.254/");
        assertThatThrownBy(() -> policy.validateConnectorConfig(ConnectorType.X, AuthMode.BEARER_TOKEN, badX))
                .isInstanceOf(ConnectorException.class);

        ConnectorConfig httpX = new ConnectorConfig();
        httpX.setApiBaseUrl("http://api.x.com");
        assertThatThrownBy(() -> policy.validateConnectorConfig(ConnectorType.X, AuthMode.BEARER_TOKEN, httpX))
                .isInstanceOf(ConnectorException.class);

        // X 通用转发：方法白名单与路径穿越/凭证注入拦截
        OutboundTargetPolicy.XTargetUris validUris = policy.buildXRequestUris(
                AuthMode.BEARER_TOKEN, "GET", "/2/users/me", Map.of("user.fields", "id")
        );
        assertThat(validUris.fullUri().toString()).startsWith("https://api.x.com/2/users/me");

        assertThatThrownBy(() -> policy.buildXRequestUris(AuthMode.BEARER_TOKEN, "CONNECT", "/2/users/me", null))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.buildXRequestUris(AuthMode.BEARER_TOKEN, "GET", "//169.254.169.254/latest", null))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.buildXRequestUris(AuthMode.BEARER_TOKEN, "GET", "/2/../admin", null))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.buildXRequestUris(AuthMode.BEARER_TOKEN, "GET", "@evil.com/steal", null))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.buildXRequestUris(AuthMode.BEARER_TOKEN, "GET", "/2/tweets\r\nX-Injected: 1", null))
                .isInstanceOf(ConnectorException.class);

        // X Web 引导页与静态脚本校验：仅允许 https://x.com 与 https://abs.twimg.com
        assertThat(policy.validateXWebOrAssetUri(URI.create("https://x.com/tesla")).getHost()).isEqualTo("x.com");
        assertThat(policy.validateXWebOrAssetUri(URI.create("https://abs.twimg.com/responsive-web/main.js")).getHost())
                .isEqualTo("abs.twimg.com");
        assertThatThrownBy(() -> policy.validateXWebOrAssetUri(URI.create("http://x.com/tesla")))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.validateXWebOrAssetUri(URI.create("https://x.com:8443/tesla")))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.validateXWebOrAssetUri(URI.create("https://evil.example/main.js")))
                .isInstanceOf(ConnectorException.class);

        // Telegram Bot 官方 URI 锁定、全局安全方法白名单与 Profile 子集白名单校验
        assertThat(policy.buildTelegramBotUri("123456:ABC-def", "getMe").toString())
                .isEqualTo("https://api.telegram.org/bot123456:ABC-def/getMe");
        assertThat(policy.buildTelegramBotUri("123456:ABC-def", "sendPhoto").toString())
                .isEqualTo("https://api.telegram.org/bot123456:ABC-def/sendPhoto");
        assertThatThrownBy(() -> policy.buildTelegramBotUri("123456@evil.com/x", "getMe"))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.buildTelegramBotUri("123456:ABC", "../getMe"))
                .isInstanceOf(ConnectorException.class);

        // 管理与生命周期方法（含大小写变形）一律被全局白名单拒绝（403）
        for (String blockedMethod : new String[]{
                "setWebhook", "SetWebhook", "deleteWebhook", "getWebhookInfo",
                "logOut", "close", "setMyCommands", "deleteMyCommands",
                "setMyName", "banChatMember", "promoteChatMember"
        }) {
            assertThatThrownBy(() -> policy.validateTelegramBotMethod(null, blockedMethod, true))
                    .as("预期全局白名单拒绝 Bot 管理方法: %s", blockedMethod)
                    .isInstanceOf(ConnectorException.class);
            assertThatThrownBy(() -> policy.buildTelegramBotUri("123456:ABC", blockedMethod))
                    .as("预期 URI 构建层同样拒绝 Bot 管理方法: %s", blockedMethod)
                    .isInstanceOf(ConnectorException.class);
        }

        // Profile 级 allowedBotMethods 可收缩子集校验与配置校验
        ConnectorConfig tgNarrow = new ConnectorConfig();
        tgNarrow.setAllowedBotMethods("sendMessage, getMe");
        policy.validateConnectorConfig(ConnectorType.TELEGRAM, AuthMode.BOT_TOKEN, tgNarrow);
        assertThat(policy.validateTelegramBotMethod(tgNarrow, "sendMessage", true)).isEqualTo("sendMessage");
        assertThat(policy.validateTelegramBotMethod(tgNarrow, "getMe", true)).isEqualTo("getMe");
        assertThatThrownBy(() -> policy.validateTelegramBotMethod(tgNarrow, "sendPhoto", true))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.validateTelegramBotMethod(tgNarrow, "getUpdates", true))
                .isInstanceOf(ConnectorException.class);

        // 配置阶段尝试在 allowedBotMethods 中夹带管理类方法或通配符一律 400 拒绝
        for (String badAllowlist : new String[]{"setWebhook", "sendMessage,logOut", "SetWebhook", "*", " , "}) {
            ConnectorConfig tgBadAllowlist = new ConnectorConfig();
            tgBadAllowlist.setAllowedBotMethods(badAllowlist);
            assertThatThrownBy(() -> policy.validateConnectorConfig(ConnectorType.TELEGRAM, AuthMode.BOT_TOKEN, tgBadAllowlist))
                    .as("预期拒绝非法 allowedBotMethods 配置: %s", badAllowlist)
                    .isInstanceOf(ConnectorException.class);
        }

        // 禁止在连接器级或请求体中自定义任意 proxyHost / proxyPort（包含 10.x / 192.168.x / 127.0.0.1 / user@169.254.169.254:80）
        for (String forbiddenProxy : new String[]{
                "127.0.0.1", "10.0.0.1", "192.168.1.1", "host.docker.internal",
                "169.254.169.254", "http://user@169.254.169.254:80", "socks5://127.0.0.1"
        }) {
            ConnectorConfig badProxyCfg = new ConnectorConfig();
            badProxyCfg.setProxyHost(forbiddenProxy);
            badProxyCfg.setProxyPort(7890);
            assertThatThrownBy(() -> policy.validateConnectorConfig(ConnectorType.X, AuthMode.BEARER_TOKEN, badProxyCfg))
                    .as("预期禁止连接器级自定义代理: %s", forbiddenProxy)
                    .isInstanceOf(ConnectorException.class);
            assertThatThrownBy(() -> policy.rejectConnectorOrRequestProxy(forbiddenProxy, 7890))
                    .isInstanceOf(ConnectorException.class);
        }

        // 仅允许运维通过服务端环境变量 MUSE_OUTBOUND_PROXY_URL 静态配置代理（默认空直连，且拦截元数据/userinfo/非法格式）
        assertThat(policy.resolveServerHttpProxy()).isEmpty();
        props.setOutboundProxyUrl("http://127.0.0.1:7890");
        assertThat(policy.resolveServerHttpProxy())
                .contains(new OutboundTargetPolicy.ServerProxy("127.0.0.1", 7890));
        for (String badServerProxy : new String[]{
                "http://169.254.169.254:80",
                "http://a@169.254.169.254:80",
                "http://metadata.google.internal:80",
                "http://[fe80::1]:8080",
                "http://127.0.0.1",
                "http://127.0.0.1:7890/path",
                "https://127.0.0.1:7890"
        }) {
            props.setOutboundProxyUrl(badServerProxy);
            assertThatThrownBy(policy::resolveServerHttpProxy)
                    .as("预期拒绝非法服务端静态代理配置: %s", badServerProxy)
                    .isInstanceOf(ConnectorException.class);
        }
        props.setOutboundProxyUrl("");
    }

    @Test
    void outboundTargetPolicyPinsTelegramBridgeToLoopbackPortAndPathWhitelist() {
        AppProperties props = new AppProperties();
        props.setTelegramBridgeUrl("http://127.0.0.1:8081");
        OutboundTargetPolicy policy = new OutboundTargetPolicy(props);

        // 合法白名单路径放行并钉死 127.0.0.1:8081
        URI meUri = policy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_ME, null);
        assertThat(meUri.toString()).isEqualTo("http://127.0.0.1:8081/bridge/me");

        // 禁止任何表单或逐请求 bridgeUrl 覆盖
        assertThatThrownBy(() -> policy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_ME, "http://127.0.0.1:8081"))
                .isInstanceOf(ConnectorException.class);
        assertThatThrownBy(() -> policy.resolvePinnedBridgeUri(TelegramRelayConstants.BRIDGE_PATH_ME, "http://169.254.169.254/"))
                .isInstanceOf(ConnectorException.class);

        // 禁止任意非白名单路径
        for (String badPath : new String[]{"/health", "/admin", "/bridge/evil", "/bridge/../health", "/latest/meta-data/"}) {
            assertThatThrownBy(() -> policy.resolvePinnedBridgeUri(badPath, null))
                    .isInstanceOf(ConnectorException.class);
        }

        // 服务端配置本身也必须严格钉死为 http://127.0.0.1:8081（不允许任意 1-65535 端口、localhost、远程 IP 或附加路径）
        assertThat(policy.parseAndValidatePinnedBridgeBase("http://127.0.0.1:8081"))
                .isEqualTo(URI.create("http://127.0.0.1:8081"));
        assertThat(policy.parseAndValidatePinnedBridgeBase("http://127.0.0.1:8081/"))
                .isEqualTo(URI.create("http://127.0.0.1:8081"));

        for (String badConfig : new String[]{
                "http://127.0.0.1:8080",
                "http://127.0.0.1:8082",
                "http://127.0.0.1:6379",
                "http://127.0.0.1:2375",
                "http://127.0.0.1:80",
                "http://127.0.0.1:9999",
                "http://localhost:8081",
                "http://127.0.0.2:8081",
                "http://169.254.169.254:8081",
                "http://tg-user-bridge:8081",
                "https://127.0.0.1:8081",
                "http://127.0.0.1",
                "http://127.0.0.1:8081/prefix"
        }) {
            assertThatThrownBy(() -> policy.parseAndValidatePinnedBridgeBase(badConfig))
                    .as("预期拒绝非法侧车配置: %s", badConfig)
                    .isInstanceOf(ConnectorException.class);
        }

        // 传输层 executeBridge 二次兜底校验：绕过策略直接传入非 8081 端口或非白名单路径也必须拒绝
        HttpClientFactory factory = new HttpClientFactory(policy);
        try {
            for (String unpinnedUri : new String[]{
                    "http://127.0.0.1:6379/bridge/me",
                    "http://127.0.0.1:8080/bridge/me",
                    "http://127.0.0.1:8081/health",
                    "http://127.0.0.1:8081/bridge/me?extra=1",
                    "http://localhost:8081/bridge/me",
                    "https://127.0.0.1:8081/bridge/me"
            }) {
                assertThatThrownBy(() -> factory.executeBridge(URI.create(unpinnedUri), Map.of(), "{}", 2000))
                        .as("预期传输层拒绝未钉死侧车 URI: %s", unpinnedUri)
                        .isInstanceOf(IOException.class);
            }
        } finally {
            factory.destroy();
        }
    }

    private DnsResolver stubDns(Map<String, InetAddress[]> records) {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] ips = records.get(host);
                if (ips == null) {
                    throw new UnknownHostException(host);
                }
                return ips;
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
    }
}
