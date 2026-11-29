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
import com.muse.connect.security.ConfigCryptoService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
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
 * SSH 纵深防护端到端集成测试（方案二）：
 * 1) 保存/导入 SSH 连接器强制校验 allowedCommandPrefixes 非空、禁止高危命令、校验 allowedSftpRoots 与 allowSftpWrite；
 * 2) 历史遗留未配置白名单的 SSH 连接器在运行时 /exec 与 /sftp/* 均默认返回 403 拒绝（Fail-Closed）；
 * 3) 已配置白名单的 SSH 连接器严格拦截 Shell 后台/重定向注入、未授权命令、SFTP 默认禁写与越界读取。
 */
@SpringBootTest
@AutoConfigureMockMvc
class SshSecurityIntegrationTest {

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
    private ConfigCryptoService configCryptoService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void enforcesSshAllowlistOnSaveAndFailClosedAtRuntimeForExecAndSftp() throws Exception {
        AdminAuthContext admin = loginAsAdmin();
        IssuedApiKey sshKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "SSH Security Test Key",
                List.of(ApiKeyScope.RELAY_SSH.getCode()),
                List.of(),
                "",
                0,
                1
        ));

        try {
            // 0. 默认开启 strictHostKeyChecking=true：未填 knownHosts 保存 SSH 连接器必须返回 400
            ConnectorProfile missingKnownHosts = buildSshProfile("ssh-no-known-hosts", "ls,uptime", null, null);
            missingKnownHosts.getConfig().setKnownHosts(null);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(missingKnownHosts)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("knownHosts")));

            // 1. 缺少 allowedCommandPrefixes 保存 SSH 连接器必须返回 400
            ConnectorProfile noAllowlist = buildSshProfile("ssh-no-allowlist", null, null, null);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(noAllowlist)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("allowedCommandPrefixes")));

            // 2. 包含高危解释器（bash）或通配符（*）必须返回 400
            ConnectorProfile badBash = buildSshProfile("ssh-bad-bash", "ls,bash", null, null);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(badBash)))
                    .andExpect(status().isBadRequest());

            ConnectorProfile badWildcard = buildSshProfile("ssh-bad-star", "*", null, null);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(badWildcard)))
                    .andExpect(status().isBadRequest());

            // 3. 非法 SFTP 根目录（/、/etc）或未配根目录却开启 allowSftpWrite 必须返回 400
            ConnectorProfile badSftpRoot = buildSshProfile("ssh-bad-sftp", "ls,uptime", "/etc", false);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(badSftpRoot)))
                    .andExpect(status().isBadRequest());

            ConnectorProfile writeWithoutRoots = buildSshProfile("ssh-bad-write", "ls,uptime", null, true);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(writeWithoutRoots)))
                    .andExpect(status().isBadRequest());

            // 4. 模拟旧版遗留库记录（无 allowedCommandPrefixes / 无 allowedSftpRoots）：运行时全部默认拒绝 403
            String legacyJson = "{\"host\":\"127.0.0.1\",\"port\":22,\"username\":\"ops\",\"password\":\"pw\"}";
            String encryptedLegacy = configCryptoService.encrypt("ssh-legacy-empty", legacyJson);
            jdbcTemplate.update(
                    "INSERT INTO connector_profile (id, name, type, auth_mode, enabled, config_json, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    "ssh-legacy-empty",
                    "Legacy Empty SSH",
                    "SSH",
                    "PASSWORD",
                    1,
                    encryptedLegacy,
                    System.currentTimeMillis()
            );

            mockMvc.perform(post("/api/relay/ssh/ssh-legacy-empty/exec")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"command\":\"ls\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error", containsString("default-deny")));

            mockMvc.perform(post("/api/relay/ssh/ssh-legacy-empty/sftp/read")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remotePath\":\"/etc/passwd\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/relay/ssh/ssh-legacy-empty/sftp/write")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remotePath\":\"/tmp/pwn\",\"content\":\"hi\",\"append\":false}"))
                    .andExpect(status().isForbidden());

            // 5. 创建合规只读 SFTP + 命令白名单 SSH 连接器，校验 Shell 注入、越界读取与默认禁写均在建连前返回 403
            ConnectorProfile validSsh = buildSshProfile("ssh-safe-test", "ls,uptime", "/opt/muse/work", false);
            mockMvc.perform(post("/api/connectors")
                            .cookie(admin.cookie())
                            .header(RelayAuthFilter.CSRF_HEADER_NAME, admin.csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(validSsh)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.config.allowedCommandPrefixes").value("ls,uptime"))
                    .andExpect(jsonPath("$.config.allowedSftpRoots").value("/opt/muse/work"));

            mockMvc.perform(post("/api/relay/ssh/ssh-safe-test/exec")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"command\":\"ls & id\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/relay/ssh/ssh-safe-test/exec")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"command\":\"ls > /tmp/out\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/relay/ssh/ssh-safe-test/sftp/read")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remotePath\":\"/etc/passwd\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/relay/ssh/ssh-safe-test/sftp/read")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remotePath\":\"/opt/muse/work/../../etc/passwd\"}"))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/relay/ssh/ssh-safe-test/sftp/write")
                            .with(testClientIp())
                            .header(RelayAuthFilter.HEADER_NAME, sshKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remotePath\":\"/opt/muse/work/a.txt\",\"content\":\"hi\",\"append\":false}"))
                    .andExpect(status().isForbidden());
        } finally {
            jdbcTemplate.update("DELETE FROM connector_profile WHERE id IN (?, ?)", "ssh-legacy-empty", "ssh-safe-test");
            apiKeyService.deleteKey(sshKey.record().getId());
        }
    }

    private ConnectorProfile buildSshProfile(
            String id,
            String allowedPrefixes,
            String allowedSftpRoots,
            Boolean allowSftpWrite
    ) {
        ConnectorProfile profile = new ConnectorProfile();
        profile.setId(id);
        profile.setName("SSH " + id);
        profile.setType(ConnectorType.SSH);
        profile.setAuthMode(AuthMode.PASSWORD);
        profile.setEnabled(true);
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setHost("127.0.0.1");
        cfg.setPort(22);
        cfg.setUsername("ops");
        cfg.setPassword("secret-pass");
        cfg.setKnownHosts("127.0.0.1 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl");
        cfg.setAllowedCommandPrefixes(allowedPrefixes);
        cfg.setAllowedSftpRoots(allowedSftpRoots);
        cfg.setAllowSftpWrite(allowSftpWrite);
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
            request.setRemoteAddr("198.51.100.22");
            return request;
        };
    }

    private record AdminAuthContext(Cookie cookie, String csrf) {}
}
