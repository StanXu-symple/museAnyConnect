package com.muse.connect.service;

import com.muse.connect.config.AuthProperties;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.SystemStats;
import com.muse.connect.repository.ConnectorProfileRepository;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.ConfigCryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class ConnectorServiceAndSqliteTest {

    @Autowired
    private ConnectorService connectorService;

    @Autowired
    private ConnectorProfileRepository connectorProfileRepository;

    @Autowired
    private ConfigCryptoService configCryptoService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AuthProperties authProperties;

    @Autowired
    private RelayActivityBuffer activityBuffer;

    @Value("${muse.data.init-dir}")
    private String initDir;

    @Value("${muse.data.sqlite-dir}")
    private String sqliteDir;

    @Value("${muse.data.log-dir}")
    private String logDir;

    @Test
    void crudEncryptsAtRestRetainsSecretsMasksOutputAndHardensVolumePermissions() throws Exception {
        // 1. 默认禁止明文导出，防止误暴露全库凭据
        assertThat(authProperties.isAllowRawExport()).isFalse();

        // 2. 数据卷各子目录及关键文件 POSIX 权限必须严格收紧为 0700 / 0600
        Path initPath = Path.of(initDir);
        Path sqlitePath = Path.of(sqliteDir);
        Path logPath = Path.of(logDir);
        Path dbFile = sqlitePath.resolve("muse-connect.db");
        Path masterKeyFile = configCryptoService.getMasterKeyFilePath();

        assertThat(Files.isDirectory(initPath)).isTrue();
        assertThat(Files.isDirectory(sqlitePath)).isTrue();
        assertThat(Files.isDirectory(logPath)).isTrue();
        assertThat(Files.exists(dbFile)).isTrue();
        assertThat(Files.exists(masterKeyFile)).isTrue();

        assertPosixPermissionsIfSupported(initPath, SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY);
        assertPosixPermissionsIfSupported(sqlitePath, SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY);
        assertPosixPermissionsIfSupported(logPath, SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY);
        assertPosixPermissionsIfSupported(dbFile, SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY);
        assertPosixPermissionsIfSupported(masterKeyFile, SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY);

        // 3. 保存 SSH 配置并校验落盘 config_json 已采用 AES-256-GCM 密文存储（无明文密码）
        ConnectorProfile ssh = new ConnectorProfile();
        ssh.setId("ssh-unit-test");
        ssh.setName("Unit Test SSH");
        ssh.setType(ConnectorType.SSH);
        ssh.setAuthMode(AuthMode.PASSWORD);
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setHost("127.0.0.1");
        cfg.setPort(2222);
        cfg.setUsername("muse");
        cfg.setPassword("super-secret-pass");
        cfg.setKnownHosts("[127.0.0.1]:2222 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl");
        cfg.setAllowedCommandPrefixes("ls,uname,uptime");
        ssh.setConfig(cfg);

        ConnectorProfile saved = connectorService.upsert(ssh);
        assertThat(saved.getConfig().getPassword()).isEqualTo(ConnectorConfig.MASK);

        String rawDbConfig = jdbcTemplate.queryForObject(
                "SELECT config_json FROM connector_profile WHERE id = ?",
                String.class,
                "ssh-unit-test"
        );
        assertThat(rawDbConfig).startsWith(SecurityConstants.CONFIG_CRYPTO_PREFIX);
        assertThat(rawDbConfig).doesNotContain("super-secret-pass");
        assertThat(rawDbConfig).doesNotContain("127.0.0.1");

        // 密文绑定 profileId 作为 GCM AAD，跨行替换密文或篡改密文必须解密失败
        assertThatThrownBy(() -> configCryptoService.decrypt("other-profile-id", rawDbConfig))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> configCryptoService.decrypt("ssh-unit-test", rawDbConfig + "A"))
                .isInstanceOf(IllegalStateException.class);

        // 提交脱敏占位密码更新名称时，数据库中原有密码必须保留不变
        saved.setName("Updated SSH Name");
        connectorService.upsert(saved);
        assertThat(connectorService.getRaw("ssh-unit-test").getConfig().getPassword())
                .isEqualTo("super-secret-pass");

        boolean afterToggle = connectorService.toggleEnabled("ssh-unit-test");
        assertThat(afterToggle).isFalse();

        SystemStats stats = connectorService.getStats();
        assertThat(stats.dbDataBytes()).isGreaterThan(0L);
        assertThat(stats.dbDataBytes()).isLessThan(4096L);

        connectorService.delete("ssh-unit-test");
    }

    @Test
    void migratesLegacyPlaintextConfigJsonToAesGcmAutomatically() {
        // 模拟旧版本遗留在 SQLite 中的明文 JSON 记录
        jdbcTemplate.update(
                "INSERT INTO connector_profile (id, name, type, auth_mode, enabled, config_json, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                "legacy-plain-x",
                "Legacy Plain X",
                "X",
                "BEARER_TOKEN",
                1,
                "{\"bearerToken\":\"legacy-raw-bearer-token\"}",
                System.currentTimeMillis()
        );
        try {
            // 迁移前也可直接兼容解密读取
            assertThat(connectorService.getRaw("legacy-plain-x").getConfig().getBearerToken())
                    .isEqualTo("legacy-raw-bearer-token");

            // 执行启动期迁移逻辑后，数据库列必须已被原地升级为 enc:v1: 密文
            int migrated = connectorProfileRepository.migrateLegacyPlaintextConfigs();
            assertThat(migrated).isGreaterThanOrEqualTo(1);

            String rawAfter = jdbcTemplate.queryForObject(
                    "SELECT config_json FROM connector_profile WHERE id = ?",
                    String.class,
                    "legacy-plain-x"
            );
            assertThat(rawAfter).startsWith(SecurityConstants.CONFIG_CRYPTO_PREFIX);
            assertThat(rawAfter).doesNotContain("legacy-raw-bearer-token");

            // 迁移后仍能正确透明解密读取
            assertThat(connectorService.getRaw("legacy-plain-x").getConfig().getBearerToken())
                    .isEqualTo("legacy-raw-bearer-token");
        } finally {
            connectorService.delete("legacy-plain-x");
        }
    }

    @Test
    void rejectsIncompatibleAuthMode() {
        ConnectorProfile bad = new ConnectorProfile();
        bad.setName("Bad Combo");
        bad.setType(ConnectorType.TELEGRAM);
        bad.setAuthMode(AuthMode.PRIVATE_KEY);
        bad.setConfig(new ConnectorConfig());

        assertThatThrownBy(() -> connectorService.upsert(bad))
                .isInstanceOf(ConnectorException.class)
                .hasMessageContaining("not supported");
    }

    @Test
    void activityRingBufferRespectsCapacity() {
        int cap = activityBuffer.capacity();
        for (int i = 0; i < cap + 25; i++) {
            activityBuffer.record("p-" + i, ConnectorType.X, "GET /2/users/me", true, 200, 5, "ok");
        }
        assertThat(activityBuffer.size()).isEqualTo(cap);
    }

    @Test
    void validatesMasksAndRetainsXCookieAuthSecrets() {
        ConnectorProfile missingCt0 = new ConnectorProfile();
        missingCt0.setId("x-cookie-bad");
        missingCt0.setName("Bad Cookie X");
        missingCt0.setType(ConnectorType.X);
        missingCt0.setAuthMode(AuthMode.COOKIE_AUTH);
        ConnectorConfig badCfg = new ConnectorConfig();
        badCfg.setAuthToken("tok-only");
        missingCt0.setConfig(badCfg);

        assertThatThrownBy(() -> connectorService.upsert(missingCt0))
                .isInstanceOf(ConnectorException.class)
                .hasMessageContaining("authToken and ct0");

        ConnectorProfile cookieX = new ConnectorProfile();
        cookieX.setId("x-cookie-unit");
        cookieX.setName("Cookie X");
        cookieX.setType(ConnectorType.X);
        cookieX.setAuthMode(AuthMode.COOKIE_AUTH);
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setAuthToken("real-auth-token-123");
        cfg.setCt0("real-ct0-csrf-456");
        cfg.setGraphqlQueryIds("CreateTweet=abc123");
        cookieX.setConfig(cfg);

        ConnectorProfile saved = connectorService.upsert(cookieX);
        assertThat(saved.getConfig().getAuthToken()).isEqualTo(ConnectorConfig.MASK);
        assertThat(saved.getConfig().getCt0()).isEqualTo(ConnectorConfig.MASK);
        assertThat(saved.getConfig().getGraphqlQueryIds()).isEqualTo("CreateTweet=abc123");

        String rawDb = jdbcTemplate.queryForObject(
                "SELECT config_json FROM connector_profile WHERE id = ?",
                String.class,
                "x-cookie-unit"
        );
        assertThat(rawDb).startsWith(SecurityConstants.CONFIG_CRYPTO_PREFIX);
        assertThat(rawDb).doesNotContain("real-auth-token-123").doesNotContain("real-ct0-csrf-456");

        // 提交脱敏占位值更新名称时，原有 authToken 与 ct0 必须保持不变
        saved.setName("Cookie X Renamed");
        connectorService.upsert(saved);
        ConnectorProfile raw = connectorService.getRaw("x-cookie-unit");
        assertThat(raw.getConfig().getAuthToken()).isEqualTo("real-auth-token-123");
        assertThat(raw.getConfig().getCt0()).isEqualTo("real-ct0-csrf-456");

        connectorService.delete("x-cookie-unit");
    }

    private void assertPosixPermissionsIfSupported(Path path, String expectedPerms) throws Exception {
        try {
            Set<PosixFilePermission> actual = Files.getPosixFilePermissions(path);
            assertThat(actual).isEqualTo(PosixFilePermissions.fromString(expectedPerms));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统跳过权限断言
        }
    }
}
