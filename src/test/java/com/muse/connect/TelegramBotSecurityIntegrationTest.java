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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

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
 * Telegram Bot 方法白名单安全策略端到端集成测试（方案二）：
 * 1) 全局安全业务方法白名单拦截 setWebhook / deleteWebhook / logOut / close / setMyCommands 等管理类方法（返回 403 且绝不触发出站请求）；
 * 2) Profile 级 allowedBotMethods 可将单个 Bot 进一步收窄至最小业务子集，并同步约束 /method/{method}、/send 与 /updates；
 * 3) 保存连接器时禁止在 allowedBotMethods 中写入任何非安全业务方法（返回 400）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class TelegramBotSecurityIntegrationTest {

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
    void enforcesGlobalAndProfileTelegramBotMethodAllowlists() throws Exception {
        AdminAuthContext admin = loginAsAdmin();
        IssuedApiKey tgKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "TG Bot Allowlist Test Key",
                List.of(ApiKeyScope.RELAY_TELEGRAM.getCode(), ApiKeyScope.CONNECTORS_READ.getCode()),
                List.of(),
                "",
                0,
                1
        ));

        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer mockTelegram = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            mockTelegram.createContext("/", exchange -> {
                upstreamCalls.incrementAndGet();
                String path = exchange.getRequestURI().getPath();
                String respJson = path.endsWith("/getMe")
                        ? "{\"ok\":true,\"result\":{\"id\":101,\"username\":\"muse_safe_bot\"}}"
                        : "{\"ok\":true,\"result\":{\"message_id\":88}}";
                byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            mockTelegram.start();
            targetPolicy.setTestLoopbackBaseUri(URI.create("http://127.0.0.1:" + mockTelegram.getAddress().getPort()));

            // 1. 保存配置时尝试在 allowedBotMethods 中加入 setWebhook / logOut 必须返回 400
            ConnectorProfile badBot = buildBotProfile("tg-bot-bad-cfg", "sendMessage,setWebhook");
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(badBot)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("setWebhook")));

            // 2. 创建未配置 allowedBotMethods 的 Bot（受全局安全业务白名单约束）
            ConnectorProfile defaultBot = buildBotProfile("tg-bot-default", null);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(defaultBot)))
                    .andExpect(status().isOk());

            // 允许安全业务方法 getMe
            mockMvc.perform(post("/api/relay/telegram/tg-bot-default/method/getMe")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.result.username").value("muse_safe_bot"));
            assertThat(upstreamCalls.get()).isEqualTo(1);

            // 管理/生命周期方法一律返回 403 且不会发起上游请求
            for (String dangerousMethod : new String[]{
                    "setWebhook", "SetWebhook", "deleteWebhook", "logOut", "close", "setMyCommands"
            }) {
                mockMvc.perform(post("/api/relay/telegram/tg-bot-default/method/" + dangerousMethod)
                                .with(testClientIp())
                                .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"url\":\"https://attacker.example/hook\"}"))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error", containsString("allowlist")));
            }
            assertThat(upstreamCalls.get()).isEqualTo(1);

            // 3. 创建进一步收窄白名单的仅通知 Bot（仅放行 sendMessage）
            ConnectorProfile notifyOnlyBot = buildBotProfile("tg-bot-notify-only", "sendMessage");
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(notifyOnlyBot)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.config.allowedBotMethods").value("sendMessage"));

            // sendMessage 允许放行
            mockMvc.perform(post("/api/relay/telegram/tg-bot-notify-only/send")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"text\":\"Alert from Muse\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            // 连通性测试 /test（内部调用 getMe）仍可用
            mockMvc.perform(post("/api/connectors/tg-bot-notify-only/test")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            // 即使 sendPhoto / getUpdates 属于全局白名单，但不在该 Bot 的收窄子集中，必须返回 403
            mockMvc.perform(post("/api/relay/telegram/tg-bot-notify-only/method/sendPhoto")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"chat_id\":\"9999\",\"photo\":\"https://example.com/a.png\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(get("/api/relay/telegram/tg-bot-notify-only/updates")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey()))
                    .andExpect(status().isForbidden());

            // 4. 上游不可达时只返回脱敏后的分类错误，绝不泄露底层异常详情、本机端口或 Bot Token
            mockTelegram.stop(0);
            MvcResult failedResult = mockMvc.perform(post("/api/relay/telegram/tg-bot-default/method/getMe")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, tgKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.statusCode").value(502))
                    .andExpect(jsonPath("$.error", containsString("upstream connection error")))
                    .andReturn();
            assertThat(failedResult.getResponse().getContentAsString())
                    .doesNotContain("123:bot-test")
                    .doesNotContain("Connection refused");

            // 清理测试连接器
            mockMvc.perform(delete("/api/connectors/tg-bot-default")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf()))
                    .andExpect(status().isOk());
            mockMvc.perform(delete("/api/connectors/tg-bot-notify-only")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf()))
                    .andExpect(status().isOk());
        } finally {
            targetPolicy.setTestLoopbackBaseUri(null);
            apiKeyService.deleteKey(tgKey.record().getId());
            mockTelegram.stop(0);
        }
    }

    private ConnectorProfile buildBotProfile(String id, String allowedBotMethods) {
        ConnectorProfile profile = new ConnectorProfile();
        profile.setId(id);
        profile.setName("Bot " + id);
        profile.setType(ConnectorType.TELEGRAM);
        profile.setAuthMode(AuthMode.BOT_TOKEN);
        profile.setEnabled(true);
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setBotToken("123:bot-test");
        cfg.setDefaultChatId("9999");
        cfg.setAllowedBotMethods(allowedBotMethods);
        profile.setConfig(cfg);
        return profile;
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

    private RequestPostProcessor testClientIp() {
        return request -> {
            request.setRemoteAddr("198.51.100.21");
            return request;
        };
    }

    private record AdminAuthContext(Cookie cookie, String csrf) {}
}
