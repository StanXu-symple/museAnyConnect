package com.muse.connect;

import com.muse.connect.TestCredentialsHelper.Credentials;
import com.muse.connect.config.ApiSecurityProperties;
import com.muse.connect.config.AuthProperties;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.CreateApiKeyRequest;
import com.muse.connect.service.ApiKeyService.IssuedApiKey;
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
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "muse.data.init-dir=./target/test-data/init-admin-auth",
        "muse.auth.username=opsadmin",
        "muse.auth.max-failed-attempts=3",
        "muse.auth.lockout-minutes=15"
})
class AdminAuthIntegrationTest {

    private static final Pattern CSRF_PATTERN = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BootstrapCredentialsManager credentialsManager;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private AuthProperties authProperties;

    @Autowired
    private ApiSecurityProperties securityProperties;

    @Test
    void protectsWebAndApiWithLoginCsrfRateLimitAndApiKey() throws Exception {
        Credentials creds = TestCredentialsHelper.read(credentialsManager);
        assertThat(creds.password()).isNotBlank().isNotEqualTo("123456");

        IssuedApiKey issued = apiKeyService.createKey(new CreateApiKeyRequest(
                "AdminTest-Key",
                List.of(ApiKeyScope.CONNECTORS_READ.getCode()),
                List.of(),
                "",
                0,
                7
        ));
        String testApiKey = issued.plainKey();

        try {
        // 1. 公开健康检查端点无需登录即可访问
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(jsonPath("$.status").value("UP"));

        // 2. 未认证的控制台与 API 请求将被拦截拒绝
        mockMvc.perform(get("/"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));

        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("请输入管理员账号")))
                .andExpect(content().string(containsString("请输入登录密码")))
                .andExpect(content().string(containsString("name=\"rememberMe\"")))
                .andExpect(content().string(containsString("保持登录状态")))
                .andExpect(content().string(containsString("localStorage.removeItem('muse_any_connect_login_cache_v1')")))
                .andExpect(content().string(not(containsString("credentials.properties"))))
                .andExpect(content().string(not(containsString("data/init"))))
                .andExpect(content().string(not(containsString("默认 admin"))))
                .andExpect(content().string(not(containsString("SQLite"))))
                .andExpect(content().string(not(containsString("id=\"rememberCredentials\""))))
                .andExpect(content().string(not(containsString("localStorage.setItem"))))
                .andExpect(content().string(not(containsString("环境变量"))));

        mockMvc.perform(get("/playground"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?next=%2Fplayground"));

        mockMvc.perform(get("/api/stats"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/connectors/export"))
                .andExpect(status().isUnauthorized());

        // 3. 手动签发的托管 X-Muse-Key 可访问数据面只读/中转接口，但禁止访问连接器管理与明文导出接口
        mockMvc.perform(get("/api/stats").header(RelayAuthFilter.HEADER_NAME, testApiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.connectorCount").isNumber());

        mockMvc.perform(get("/api/connectors/export").header(RelayAuthFilter.HEADER_NAME, testApiKey))
                .andExpect(status().isForbidden());

        // 4. 连续登录失败 3 次后触发 IP 临时锁定（且旧硬编码密码 123456 必然失败）
        mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.10");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", "123456"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.10");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", "wrong2"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.10");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", "wrong3"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // 5. 未锁定 IP 使用 data/init/credentials.properties 中的随机强密码正常登录
        MvcResult loginResult = mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.20");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", creds.password())
                        .param("next", "//evil.example/steal"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andReturn();

        String setCookie = loginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        assertThat(setCookie).contains("MUSE_SESSION=", "HttpOnly", "SameSite=Lax");
        assertThat(setCookie).doesNotContain("Max-Age=");

        // 勾选保持登录状态时下发受控长效 HttpOnly Cookie
        MvcResult rememberLoginResult = mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.21");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", creds.password())
                        .param("rememberMe", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andReturn();
        String rememberSetCookie = rememberLoginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(rememberSetCookie).isNotNull();
        assertThat(rememberSetCookie).contains("MUSE_SESSION=", "HttpOnly", "SameSite=Lax", "Max-Age=604800");

        String sessionId = extractCookieValue(setCookie, RelayAuthFilter.SESSION_COOKIE_NAME);
        Cookie sessionCookie = new Cookie(RelayAuthFilter.SESSION_COOKIE_NAME, sessionId);

        // 6. 已认证访问控制台首页可正常渲染用户信息与 CSRF 令牌
        MvcResult homeResult = mockMvc.perform(get("/").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(creds.username())))
                .andExpect(content().string(containsString("退出")))
                .andReturn();

        String csrfToken = extractCsrfToken(homeResult.getResponse().getContentAsString());
        assertThat(csrfToken).isNotBlank();

        // 7. 未携带 CSRF 令牌的 Web 写操作 POST 返回 403；默认配置 allowRawExport=false 时携带 CSRF 导出明文同样被拒绝（403）
        mockMvc.perform(post("/connectors/export").cookie(sessionCookie))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/connectors/export")
                        .cookie(sessionCookie)
                        .param("_csrf", csrfToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/connectors/export").cookie(sessionCookie))
                .andExpect(status().isForbidden());

        // 8. 已认证会话调用 /api/** 写操作 POST 时必须附带 X-CSRF-Token 请求头
        String payload = """
                {"id":"tg-auth-test","name":"Auth TG","type":"TELEGRAM","authMode":"BOT_TOKEN","enabled":true,"config":{"botToken":"123:abc"}}
                """;
        mockMvc.perform(post("/api/connectors")
                        .cookie(sessionCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/connectors")
                        .cookie(sessionCookie)
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("tg-auth-test"));

        // 删除连接器属于管理面接口，API Key 必须被拒绝（403），仅允许管理员会话 + CSRF 执行
        mockMvc.perform(delete("/api/connectors/tg-auth-test")
                        .header(RelayAuthFilter.HEADER_NAME, testApiKey))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/connectors/tg-auth-test")
                        .cookie(sessionCookie)
                        .header(RelayAuthFilter.CSRF_HEADER_NAME, csrfToken))
                .andExpect(status().isOk());

        // 9. 退出登录后会话立即失效
        mockMvc.perform(post("/logout")
                        .cookie(sessionCookie)
                        .param("_csrf", csrfToken))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?loggedOut=1"));

        mockMvc.perform(get("/").cookie(sessionCookie))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        } finally {
            apiKeyService.deleteKey(issued.record().getId());
        }
    }

    @Test
    void sendsCspAndConditionalHstsAndSecureCookie() throws Exception {
        Credentials creds = TestCredentialsHelper.read(credentialsManager);

        // 1. 默认明文 HTTP：始终下发 CSP，不下发 HSTS，登录 Cookie 不强制带 Secure
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(header().string(SecurityConstants.HEADER_CSP, SecurityConstants.VALUE_CSP))
                .andExpect(header().doesNotExist(SecurityConstants.HEADER_HSTS));

        MvcResult plainLogin = mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.88");
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", creds.password()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string(SecurityConstants.HEADER_CSP, SecurityConstants.VALUE_CSP))
                .andExpect(header().doesNotExist(SecurityConstants.HEADER_HSTS))
                .andReturn();
        String plainSetCookie = plainLogin.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(plainSetCookie).isNotNull();
        assertThat(plainSetCookie).contains("HttpOnly", "SameSite=Lax");
        assertThat(plainSetCookie).doesNotContain("Secure");

        // 2. HTTPS 请求：自动下发 HSTS，且登录 Cookie 自动携带 Secure
        MvcResult httpsLogin = mockMvc.perform(post("/login")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.89");
                            req.setSecure(true);
                            return req;
                        })
                        .param("username", creds.username())
                        .param("password", creds.password()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string(SecurityConstants.HEADER_CSP, SecurityConstants.VALUE_CSP))
                .andExpect(header().string(SecurityConstants.HEADER_HSTS, SecurityConstants.VALUE_HSTS))
                .andReturn();
        String httpsSetCookie = httpsLogin.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(httpsSetCookie).isNotNull();
        assertThat(httpsSetCookie).contains("HttpOnly", "SameSite=Lax", "Secure");

        // 3. 显式开启 forceSecureCookie=true 后：即使直连为明文 HTTP，也强制下发 HSTS 与 Secure Cookie
        boolean previousForceSecure = authProperties.isForceSecureCookie();
        authProperties.setForceSecureCookie(true);
        try {
            MvcResult forcedLogin = mockMvc.perform(post("/login")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.90");
                                return req;
                            })
                            .param("username", creds.username())
                            .param("password", creds.password()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string(SecurityConstants.HEADER_CSP, SecurityConstants.VALUE_CSP))
                    .andExpect(header().string(SecurityConstants.HEADER_HSTS, SecurityConstants.VALUE_HSTS))
                    .andReturn();
            String forcedSetCookie = forcedLogin.getResponse().getHeader(HttpHeaders.SET_COOKIE);
            assertThat(forcedSetCookie).isNotNull();
            assertThat(forcedSetCookie).contains("HttpOnly", "SameSite=Lax", "Secure");
        } finally {
            authProperties.setForceSecureCookie(previousForceSecure);
        }
        // 4. 关闭 allowCloudflareInsights 时，CSP 自动切换为纯同源严格策略
        boolean previousAllowCf = securityProperties.isAllowCloudflareInsights();
        securityProperties.setAllowCloudflareInsights(false);
        try {
            mockMvc.perform(get("/login"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(SecurityConstants.HEADER_CSP, SecurityConstants.VALUE_CSP_STRICT));
        } finally {
            securityProperties.setAllowCloudflareInsights(previousAllowCf);
        }
    }

    private String extractCookieValue(String setCookieHeader, String name) {
        String prefix = name + "=";
        int start = setCookieHeader.indexOf(prefix);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int valueStart = start + prefix.length();
        int end = setCookieHeader.indexOf(';', valueStart);
        return end > 0 ? setCookieHeader.substring(valueStart, end) : setCookieHeader.substring(valueStart);
    }

    private String extractCsrfToken(String html) {
        Matcher matcher = CSRF_PATTERN.matcher(html);
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }
}
