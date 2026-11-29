package com.muse.connect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muse.connect.TestCredentialsHelper.Credentials;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.security.OutboundTargetPolicy;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.CreateApiKeyRequest;
import com.muse.connect.service.ApiKeyService.IssuedApiKey;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SSRF 防护端到端集成测试：
 * 1) 校验 X / Telegram Bot / Telegram User 均拒绝自定义第三方/私网/云元数据 apiBaseUrl 与代理主机；
 * 2) 校验 Telegram 交互式登录接口拒绝逐请求 bridgeUrl 覆盖；
 * 3) 校验 Apache HttpClient 5 严格禁用 302 自动重定向，绝不向重定向内网陷阱发送请求或泄露认证头；
 * 4) 校验 X 通用转发拒绝非法 HTTP 方法与路径穿越/双斜杠注入。
 */
@SpringBootTest
@AutoConfigureMockMvc
class SsrfProtectionIntegrationTest {

    private static final Pattern CSRF_PATTERN = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BootstrapCredentialsManager credentialsManager;

    @Autowired
    private OutboundTargetPolicy targetPolicy;

    @Test
    void rejectsCustomBaseUrlMetadataProxyAndBridgeUrlOverride() throws Exception {
        AdminAuthContext admin = loginAsAdmin();

        // 1. X 连接器拒绝自定义内网/元数据/第三方 apiBaseUrl
        ConnectorProfile xBad = new ConnectorProfile();
        xBad.setId("x-ssrf-bad");
        xBad.setName("SSRF X");
        xBad.setType(ConnectorType.X);
        xBad.setAuthMode(AuthMode.BEARER_TOKEN);
        ConnectorConfig xBadCfg = new ConnectorConfig();
        xBadCfg.setApiBaseUrl("http://169.254.169.254/");
        xBadCfg.setBearerToken("secret-token");
        xBad.setConfig(xBadCfg);

        mockMvc.perform(post("/api/connectors")
                        .cookie(admin.cookie())
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(xBad)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("https://api.x.com")));

        // 2. Telegram Bot 连接器拒绝非官方 apiBaseUrl 与云元数据代理主机
        ConnectorProfile tgBad = new ConnectorProfile();
        tgBad.setId("tg-ssrf-bad");
        tgBad.setName("SSRF TG");
        tgBad.setType(ConnectorType.TELEGRAM);
        tgBad.setAuthMode(AuthMode.BOT_TOKEN);
        ConnectorConfig tgBadCfg = new ConnectorConfig();
        tgBadCfg.setApiBaseUrl("https://evil.example");
        tgBadCfg.setBotToken("123:secret");
        tgBad.setConfig(tgBadCfg);

        mockMvc.perform(post("/api/connectors")
                        .cookie(admin.cookie())
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(tgBad)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("https://api.telegram.org")));

        // 2b. 连接器配置禁止填写任意 proxyHost / proxyPort（含 10.x / 192.168.x / 127.0.0.1 / user@169.254.169.254:80）
        tgBadCfg.setApiBaseUrl(null);
        for (String blockedProxy : new String[]{"169.254.169.254", "10.0.0.5", "192.168.1.10", "127.0.0.1", "http://user@169.254.169.254:80"}) {
            tgBadCfg.setProxyHost(blockedProxy);
            tgBadCfg.setProxyPort(7890);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(tgBad)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("MUSE_OUTBOUND_PROXY_URL")));
        }

        // 4b. Telegram 交互式登录接口同样禁止逐请求传入 proxyHost / proxyPort
        mockMvc.perform(post("/api/connectors/telegram/auth/start")
                        .cookie(admin.cookie())
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiId\":12345,\"apiHash\":\"hash\",\"phone\":\"+8613800138000\",\"proxyHost\":\"10.0.0.1\",\"proxyPort\":7890}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("MUSE_OUTBOUND_PROXY_URL")));

        // 3. Telegram 个人号连接器拒绝在 apiBaseUrl 中填写任何自定义侧车地址
        ConnectorProfile tgUserBad = new ConnectorProfile();
        tgUserBad.setId("tg-user-ssrf-bad");
        tgUserBad.setName("SSRF TG User");
        tgUserBad.setType(ConnectorType.TELEGRAM);
        tgUserBad.setAuthMode(AuthMode.USER_SESSION);
        ConnectorConfig tgUserCfg = new ConnectorConfig();
        tgUserCfg.setApiBaseUrl("http://127.0.0.1:9999");
        tgUserCfg.setTelegramApiId(12345);
        tgUserCfg.setTelegramApiHash("hash");
        tgUserCfg.setTelegramSession("tg_sess_v1:demo");
        tgUserBad.setConfig(tgUserCfg);

        mockMvc.perform(post("/api/connectors")
                        .cookie(admin.cookie())
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(tgUserBad)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("127.0.0.1")));

        // 4. Telegram 扫码登录接口同样禁止 bridgeUrl 逐请求覆盖
        mockMvc.perform(post("/api/connectors/telegram/auth/qr/start")
                        .cookie(admin.cookie())
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiId\":12345,\"apiHash\":\"hash\",\"bridgeUrl\":\"http://169.254.169.254/\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("127.0.0.1")));
    }

    @Test
    void disablesHttpRedirectsAndBlocksUnsafeRelayMethodOrPath() throws Exception {
        AdminAuthContext admin = loginAsAdmin();
        IssuedApiKey issuedKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "SSRF Redirect Test Key",
                List.of(ApiKeyScope.RELAY_X.getCode()),
                List.of("x-redirect-test"),
                "",
                0,
                1
        ));

        AtomicInteger trapHits = new AtomicInteger();
        HttpServer trapServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer redirectUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            trapServer.createContext("/", exchange -> {
                trapHits.incrementAndGet();
                byte[] body = "{\"secret\":\"metadata-leaked\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            trapServer.start();
            String trapUrl = "http://127.0.0.1:" + trapServer.getAddress().getPort() + "/latest/meta-data/";

            redirectUpstream.createContext("/2/redirect-test", exchange -> {
                exchange.getResponseHeaders().add("Location", trapUrl);
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            redirectUpstream.start();

            targetPolicy.setTestLoopbackBaseUri(URI.create("http://127.0.0.1:" + redirectUpstream.getAddress().getPort()));

            // 创建合规的 X Bearer 连接器（不设自定义 apiBaseUrl）
            ConnectorProfile profile = new ConnectorProfile();
            profile.setId("x-redirect-test");
            profile.setName("Redirect Test X");
            profile.setType(ConnectorType.X);
            profile.setAuthMode(AuthMode.BEARER_TOKEN);
            ConnectorConfig cfg = new ConnectorConfig();
            cfg.setBearerToken("super-secret-bearer");
            profile.setConfig(cfg);

            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(profile)))
                    .andExpect(status().isOk());

            // 1. 上游返回 302 指向内网陷阱地址时，Apache HttpClient 5 不得跟随重定向
            mockMvc.perform(post("/api/relay/x/x-redirect-test/request")
                            .header(RelayAuthFilter.HEADER_NAME, issuedKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"method\":\"GET\",\"path\":\"/2/redirect-test\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.statusCode").value(302));
            assertThat(trapHits.get()).isZero();

            // 2. 禁止非法方法与路径穿越/协议相对路径注入
            mockMvc.perform(post("/api/relay/x/x-redirect-test/request")
                            .header(RelayAuthFilter.HEADER_NAME, issuedKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"method\":\"CONNECT\",\"path\":\"/2/users/me\"}"))
                    .andExpect(status().isBadRequest());

            mockMvc.perform(post("/api/relay/x/x-redirect-test/request")
                            .header(RelayAuthFilter.HEADER_NAME, issuedKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"method\":\"GET\",\"path\":\"//169.254.169.254/latest/meta-data/\"}"))
                    .andExpect(status().isBadRequest());

            mockMvc.perform(post("/api/relay/x/x-redirect-test/request")
                            .header(RelayAuthFilter.HEADER_NAME, issuedKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"method\":\"GET\",\"path\":\"/2/../admin\"}"))
                    .andExpect(status().isBadRequest());

            mockMvc.perform(delete("/api/connectors/x-redirect-test")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf()))
                    .andExpect(status().isOk());
        } finally {
            targetPolicy.setTestLoopbackBaseUri(null);
            apiKeyService.deleteKey(issuedKey.record().getId());
            redirectUpstream.stop(0);
            trapServer.stop(0);
        }
    }

    private AdminAuthContext loginAsAdmin() throws Exception {
        Credentials creds = TestCredentialsHelper.read(credentialsManager);
        MvcResult loginResult = mockMvc.perform(post("/login")
                        .param("username", creds.username())
                        .param("password", creds.password()))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String setCookie = loginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        String prefix = RelayAuthFilter.SESSION_COOKIE_NAME + "=";
        int start = setCookie.indexOf(prefix) + prefix.length();
        int end = setCookie.indexOf(';', start);
        Cookie cookie = new Cookie(
                RelayAuthFilter.SESSION_COOKIE_NAME,
                end > 0 ? setCookie.substring(start, end) : setCookie.substring(start)
        );
        MvcResult home = mockMvc.perform(get("/").cookie(cookie)).andExpect(status().isOk()).andReturn();
        Matcher matcher = CSRF_PATTERN.matcher(home.getResponse().getContentAsString());
        assertThat(matcher.find()).isTrue();
        return new AdminAuthContext(cookie, matcher.group(1));
    }

    private record AdminAuthContext(Cookie cookie, String csrf) {}
}
