package com.muse.connect;

import com.muse.connect.TestCredentialsHelper.Credentials;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.model.ApiKeyRecord;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.ApiRoutePolicy;
import com.muse.connect.security.ApiRoutePolicy.RouteRequirement;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.CreateApiKeyRequest;
import com.muse.connect.service.ApiKeyService.IssuedApiKey;
import com.muse.connect.service.ApiKeyService.RotatedApiKey;
import com.muse.connect.service.ConnectorService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 方案 B（托管 API 密钥全生命周期 + 纵深安全防护）端到端集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "muse.data.init-dir=./target/test-data/init-sec-test",
        "muse.auth.username=secadmin",
        "muse.security.rate-limit-rpm=60",
        "muse.security.rate-limit-burst=10",
        "muse.security.max-failed-attempts=3",
        "muse.security.lockout-minutes=15",
        "muse.security.default-key-ttl-days=30",
        "muse.security.rotation-grace-hours=24"
})
class ApiKeySecurityIntegrationTest {

    private static final Pattern CSRF_PATTERN = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private ConnectorService connectorService;

    @Autowired
    private ApiRoutePolicy apiRoutePolicy;

    @Autowired
    private BootstrapCredentialsManager credentialsManager;

    @Autowired
    private RelayActivityBuffer activityBuffer;

    @Test
    void scansApiAccessAnnotationsAcrossAllControllersWithDefaultDeny() {
        // 确认从 Spring MVC RequestMappingHandlerMapping 自动扫描出的全部控制器路由策略符合预期
        assertThat(apiRoutePolicy.resolve("GET", "/api/connectors/export").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("GET", "/api/connectors/%65xport").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("POST", "/api/connectors/import").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("POST", "/api/connectors").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("DELETE", "/api/connectors/sec-x-one").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("POST", "/api/connectors/sec-x-one/toggle").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("POST", "/api/connectors/telegram/auth/start").adminOnly()).isTrue();
        assertThat(apiRoutePolicy.resolve("GET", "/api/unmapped/endpoint").adminOnly()).isTrue();

        RouteRequirement xTweet = apiRoutePolicy.resolve("POST", "/api/relay/x/x-main/tweet");
        assertThat(xTweet.adminOnly()).isFalse();
        assertThat(xTweet.requiredScope()).isEqualTo(ApiKeyScope.RELAY_X);
        assertThat(xTweet.targetProfileId()).isEqualTo("x-main");

        RouteRequirement tgDialogs = apiRoutePolicy.resolve("GET", "/api/relay/telegram/tg-user/dialogs");
        assertThat(tgDialogs.adminOnly()).isFalse();
        assertThat(tgDialogs.requiredScope()).isEqualTo(ApiKeyScope.RELAY_TELEGRAM);
        assertThat(tgDialogs.targetProfileId()).isEqualTo("tg-user");

        RouteRequirement sshExec = apiRoutePolicy.resolve("POST", "/api/relay/ssh/prod-box/exec");
        assertThat(sshExec.adminOnly()).isFalse();
        assertThat(sshExec.requiredScope()).isEqualTo(ApiKeyScope.RELAY_SSH);
        assertThat(sshExec.targetProfileId()).isEqualTo("prod-box");

        RouteRequirement aiDoc = apiRoutePolicy.resolve("GET", "/api/ai/llms.txt");
        assertThat(aiDoc.adminOnly()).isFalse();
        assertThat(aiDoc.requiredScope()).isEqualTo(ApiKeyScope.AI_DOCS);

        RouteRequirement testConn = apiRoutePolicy.resolve("POST", "/api/connectors/sec-x-one/test");
        assertThat(testConn.adminOnly()).isFalse();
        assertThat(testConn.requiredScope()).isEqualTo(ApiKeyScope.CONNECTORS_READ);
        assertThat(testConn.targetProfileId()).isEqualTo("sec-x-one");
    }

    @Test
    void startsWithZeroAutoGeneratedApiKeysUntilAdminIssuesOneManually() {
        // 首次启动绝不自动生成任何默认 API Key，所有 API Key 均须管理员在 /api-keys 手动签发
        assertThat(apiKeyService.listKeys()).isEmpty();
        assertThat(apiKeyService.hasAnyActiveKey()).isFalse();
    }

    @Test
    void enforcesAdminPlaneIsolationScopesProfilesIpAllowlistRateLimitLockoutAndRotation() throws Exception {
        // 1. 弱默认密钥 123456789 必须被拒绝
        mockMvc.perform(get("/api/stats")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.1");
                            return req;
                        })
                        .header(RelayAuthFilter.HEADER_NAME, "123456789"))
                .andExpect(status().isUnauthorized());

        // 2. 准备两个测试连接器，用于验证 Profile 级别最小权限绑定
        ConnectorProfile p1 = buildXProfile("sec-x-one", "Sec X One");
        ConnectorProfile p2 = buildXProfile("sec-x-two", "Sec X Two");
        connectorService.upsert(p1);
        connectorService.upsert(p2);

        // 3. 管理员登录并访问 /api-keys 控制台页面
        AdminCtx admin = loginAdmin();
        mockMvc.perform(get("/api-keys").cookie(admin.cookie()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("API 密钥与风控管理")));

        // 4. 通过控制台 POST /api-keys/create 签发最小权限密钥（仅允许 connectors:read + ai:docs，仅绑定 sec-x-one，限定 IP 与限流）
        MvcResult createResult = mockMvc.perform(post("/api-keys/create")
                        .cookie(admin.cookie())
                        .param("_csrf", admin.csrf())
                        .param("name", "Scoped-Agent")
                        .param("scopes", ApiKeyScope.CONNECTORS_READ.getCode(), ApiKeyScope.AI_DOCS.getCode())
                        .param("allowedProfileIds", "sec-x-one")
                        .param("allowedCidrs", "198.51.100.0/24")
                        .param("rateLimitRpm", "3")
                        .param("ttlDays", "30"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/api-keys"))
                .andReturn();

        String plainKey = (String) createResult.getFlashMap().get("createdPlainKey");
        assertThat(plainKey).isNotBlank().startsWith(SecurityConstants.API_KEY_PREFIX);

        String createdKeyId = apiKeyService.listKeys().stream()
                .filter(k -> "Scoped-Agent".equals(k.getName()))
                .findFirst()
                .orElseThrow()
                .getId();

        IssuedApiKey highRateKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "Rotation-Test-Key",
                List.of(ApiKeyScope.CONNECTORS_READ.getCode()),
                List.of(),
                "",
                60,
                30
        ));

        try {
            // 5. 高危管理面接口禁止 API Key 访问（即使同时附带管理员 Cookie，也不能静默降级绕过）
            mockMvc.perform(get("/api/connectors/export")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/connectors")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(delete("/api/connectors/sec-x-one")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isForbidden());

            // 6. 单密钥 IP 白名单校验 + 抗 X-Forwarded-For 伪造
            mockMvc.perform(get("/api/stats")
                            .with(req -> {
                                req.setRemoteAddr("203.0.113.99");
                                req.addHeader("X-Forwarded-For", "198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isForbidden());

            // 7. Scope 校验：未授予 relay:x，调用 /api/relay/x/** 返回 403
            mockMvc.perform(get("/api/relay/x/sec-x-one/search")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .param("query", "test")
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isForbidden());

            // 8. Profile 绑定校验：允许读 sec-x-one，禁止读 sec-x-two，列表自动过滤仅返回 sec-x-one
            mockMvc.perform(get("/api/connectors/sec-x-two")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isForbidden());

            mockMvc.perform(get("/api/connectors/sec-x-one")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isOk())
                    .andExpect(header().string(SecurityConstants.HEADER_RATE_LIMIT, "3"))
                    .andExpect(jsonPath("$.id").value("sec-x-one"));

            mockMvc.perform(get("/api/connectors")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].id").value("sec-x-one"));

            // 9. 速率限制校验：第 3 次成功，第 4 次超过 rateLimitRpm=3 突发上限返回 429 + Retry-After
            mockMvc.perform(get("/api/ai/catalog")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/ai/catalog")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, plainKey))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

            // 10. 连续提交无效 API Key 触发按 IP 防爆破锁定（429），且不影响管理员登录通道
            String attackerIp = "203.0.113.200";
            mockMvc.perform(get("/api/stats").with(r -> { r.setRemoteAddr(attackerIp); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, "mk_fake_wrong1"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/stats").with(r -> { r.setRemoteAddr(attackerIp); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, "mk_fake_wrong2"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/stats").with(r -> { r.setRemoteAddr(attackerIp); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, "mk_fake_wrong3"))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

            // 锁定期间即使换用合法密钥也会被该 IP 锁定拒绝
            mockMvc.perform(get("/api/stats").with(r -> { r.setRemoteAddr(attackerIp); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, highRateKey.plainKey()))
                    .andExpect(status().isTooManyRequests());

            // 管理员登录锁定与 API 锁定独立，同一 IP 管理员仍可登录排障
            Credentials creds = TestCredentialsHelper.read(credentialsManager);
            mockMvc.perform(post("/login").with(r -> { r.setRemoteAddr(attackerIp); return r; })
                            .param("username", creds.username())
                            .param("password", creds.password()))
                    .andExpect(status().is3xxRedirection());

            // 11. 平滑轮换：签发新密钥，旧密钥在宽限期内仍可用，新密钥立即可用
            RotatedApiKey rotated = apiKeyService.rotateKey(highRateKey.record().getId(), 24);
            try {
                mockMvc.perform(get("/api/stats")
                                .with(r -> { r.setRemoteAddr("198.51.100.55"); return r; })
                                .header(RelayAuthFilter.HEADER_NAME, highRateKey.plainKey()))
                        .andExpect(status().isOk());
                mockMvc.perform(get("/api/stats")
                                .with(r -> { r.setRemoteAddr("198.51.100.55"); return r; })
                                .header(RelayAuthFilter.HEADER_NAME, rotated.plainKey()))
                        .andExpect(status().isOk());

                // 12. 即时吊销：吊销后立即返回 401
                mockMvc.perform(post("/api-keys/" + rotated.newRecord().getId() + "/revoke")
                                .cookie(admin.cookie())
                                .param("_csrf", admin.csrf()))
                        .andExpect(status().is3xxRedirection())
                        .andExpect(redirectedUrl("/api-keys"));

                mockMvc.perform(get("/api/stats")
                                .with(r -> { r.setRemoteAddr("198.51.100.56"); return r; })
                                .header(RelayAuthFilter.HEADER_NAME, rotated.plainKey()))
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.error", containsString("revoked")));
            } finally {
                apiKeyService.deleteKey(rotated.newRecord().getId());
            }
        } finally {
            apiKeyService.deleteKey(createdKeyId);
            apiKeyService.deleteKey(highRateKey.record().getId());
            connectorService.delete("sec-x-one");
            connectorService.delete("sec-x-two");
        }
    }

    @Test
    void scopesStatsAndAiDocsByProfileAndScopeWithoutCrossProfileLeak() throws Exception {
        connectorService.upsert(buildXProfile("stats-x-a", "Stats X A"));
        connectorService.upsert(buildXProfile("stats-x-b", "Stats X B"));

        // 写入跨 Profile、跨类型的活动流水（含 X 与 SSH 记录）
        activityBuffer.record("stats-x-a", ConnectorType.X, "GET /2/users/me", true, 200, 12, "ok");
        activityBuffer.record("stats-x-b", ConnectorType.X, "POST /2/tweets", true, 201, 20, "ok");
        activityBuffer.record("stats-ssh-hidden", ConnectorType.SSH, "exec: ls", true, 200, 15, "exit=0");

        // 密钥 A：仅授予 connectors:read + ai:docs 且绑定 stats-x-a（不含 relay:* 权限）
        IssuedApiKey readOnlyKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "Stats ReadOnly Scoped",
                List.of(ApiKeyScope.CONNECTORS_READ.getCode(), ApiKeyScope.AI_DOCS.getCode()),
                List.of("stats-x-a"),
                "",
                60,
                7
        ));
        // 密钥 B：授予 connectors:read + relay:x 且绑定 stats-x-a
        IssuedApiKey xRelayKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "Stats X Relay Scoped",
                List.of(ApiKeyScope.CONNECTORS_READ.getCode(), ApiKeyScope.RELAY_X.getCode()),
                List.of("stats-x-a"),
                "",
                60,
                7
        ));

        try {
            // 1. 仅 connectors:read 的密钥：只看到绑定的 1 个连接器，不暴露全局 DB/JVM 指标，且 recentActivity 为空（无跨 Profile/SSH 泄漏）
            mockMvc.perform(get("/api/stats")
                            .with(r -> { r.setRemoteAddr("198.51.100.71"); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, readOnlyKey.plainKey()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.stats.connectorCount").value(1))
                    .andExpect(jsonPath("$.stats.enabledCount").value(1))
                    .andExpect(jsonPath("$.stats.dbDataBytes").value(0))
                    .andExpect(jsonPath("$.stats.jvmUsedMemoryMb").value(0))
                    .andExpect(jsonPath("$.stats.activityCount").value(0))
                    .andExpect(jsonPath("$.recentActivity.length()").value(0));

            // 2. 授予 relay:x 且绑定 stats-x-a 的密钥：仅看到 stats-x-a 的 X 活动，看不到 stats-x-b 或 stats-ssh-hidden
            MvcResult xStats = mockMvc.perform(get("/api/stats")
                            .with(r -> { r.setRemoteAddr("198.51.100.72"); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, xRelayKey.plainKey()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.stats.connectorCount").value(1))
                    .andExpect(jsonPath("$.recentActivity.length()").value(1))
                    .andExpect(jsonPath("$.recentActivity[0].profileId").value("stats-x-a"))
                    .andReturn();
            assertThat(xStats.getResponse().getContentAsString())
                    .doesNotContain("stats-x-b")
                    .doesNotContain("stats-ssh-hidden")
                    .doesNotContain("exec: ls");

            // 3. 绑定 stats-x-a 的密钥拉取 /api/ai/llms.txt 与 /api/ai/catalog 时同样不得泄漏 stats-x-b
            MvcResult llms = mockMvc.perform(get("/api/ai/llms.txt")
                            .with(r -> { r.setRemoteAddr("198.51.100.71"); return r; })
                            .header(RelayAuthFilter.HEADER_NAME, readOnlyKey.plainKey()))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(llms.getResponse().getContentAsString())
                    .contains("stats-x-a")
                    .doesNotContain("stats-x-b");

            // 4. 管理员会话仍可见完整全局统计与最近活动记录
            AdminCtx admin = loginAdmin();
            mockMvc.perform(get("/api/stats")
                            .cookie(admin.cookie()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.stats.connectorCount").value(2))
                    .andExpect(jsonPath("$.stats.dbDataBytes").isNumber());
        } finally {
            apiKeyService.deleteKey(readOnlyKey.record().getId());
            apiKeyService.deleteKey(xRelayKey.record().getId());
            connectorService.delete("stats-x-a");
            connectorService.delete("stats-x-b");
        }
    }

    private ConnectorProfile buildXProfile(String id, String name) {
        ConnectorProfile profile = new ConnectorProfile();
        profile.setId(id);
        profile.setName(name);
        profile.setType(ConnectorType.X);
        profile.setAuthMode(AuthMode.BEARER_TOKEN);
        profile.setEnabled(true);
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setBearerToken("secret-token-" + id);
        profile.setConfig(cfg);
        return profile;
    }

    private AdminCtx loginAdmin() throws Exception {
        Credentials creds = TestCredentialsHelper.read(credentialsManager);
        MvcResult loginResult = mockMvc.perform(post("/login")
                        .with(r -> { r.setRemoteAddr("198.51.100.2"); return r; })
                        .param("username", creds.username())
                        .param("password", creds.password()))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String setCookie = loginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        String prefix = RelayAuthFilter.SESSION_COOKIE_NAME + "=";
        int start = setCookie.indexOf(prefix) + prefix.length();
        int end = setCookie.indexOf(';', start);
        Cookie cookie = new Cookie(RelayAuthFilter.SESSION_COOKIE_NAME, end > 0 ? setCookie.substring(start, end) : setCookie.substring(start));

        MvcResult home = mockMvc.perform(get("/").cookie(cookie)).andExpect(status().isOk()).andReturn();
        Matcher m = CSRF_PATTERN.matcher(home.getResponse().getContentAsString());
        assertThat(m.find()).isTrue();
        return new AdminCtx(cookie, m.group(1));
    }

    private record AdminCtx(Cookie cookie, String csrf) {}
}
