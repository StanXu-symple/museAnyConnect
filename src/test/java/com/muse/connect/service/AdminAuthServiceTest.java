package com.muse.connect.service;

import com.muse.connect.config.AuthProperties;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.security.BootstrapCredentialsManager;
import com.muse.connect.service.AdminAuthService.AdminSession;
import com.muse.connect.service.AdminAuthService.AuthResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 管理员认证服务与数据卷初始化凭据文件（data/init/credentials.properties）单元测试。
 */
class AdminAuthServiceTest {

    @Test
    void autoGeneratesStrongAdminPasswordInInitDirWithoutApiKeyAndReusesAcrossRestarts(@TempDir Path tempInitDir) throws Exception {
        AuthProperties props = new AuthProperties();
        props.setUsername("opsadmin");

        // 1. 首次启动：文件不存在时仅自动生成高熵随机管理员密码，不自动生成任何默认 API Key
        BootstrapCredentialsManager firstBoot = new BootstrapCredentialsManager(tempInitDir, props.getUsername());
        Path file = firstBoot.getCredentialsFilePath();
        assertThat(firstBoot.isNewlyGenerated()).isTrue();
        assertThat(Files.exists(file)).isTrue();

        Properties persisted = loadProps(file);
        String generatedPassword = persisted.getProperty(SecurityConstants.INIT_PROP_ADMIN_PASSWORD);
        assertThat(persisted.getProperty(SecurityConstants.INIT_PROP_ADMIN_USERNAME)).isEqualTo("opsadmin");
        assertThat(generatedPassword).isNotBlank().hasSizeGreaterThanOrEqualTo(20).isNotEqualTo("123456");
        assertThat(persisted.getProperty("relay.api-key")).isNull();

        AdminAuthService service = new AdminAuthService(props, firstBoot);
        // 消费后管理器内存中的明文密码副本必须被清除
        assertThat(firstBoot.consumeAdminPassword()).isNull();
        assertThat(service.isEnabled()).isTrue();

        // 拒绝旧硬编码弱密码 123456，接受生成的随机强密码
        assertThat(service.authenticate("opsadmin", "123456", "10.0.0.1").status())
                .isEqualTo(AuthResult.Status.INVALID_CREDENTIALS);
        AuthResult ok = service.authenticate("opsadmin", generatedPassword, "10.0.0.1");
        assertThat(ok.status()).isEqualTo(AuthResult.Status.SUCCESS);
        assertThat(ok.session()).isNotNull();
        assertThat(service.resolveSession(ok.session().id())).isPresent();
        assertThat(service.verifyCsrf(ok.session(), ok.session().csrfToken())).isTrue();
        assertThat(service.verifyCsrf(ok.session(), "wrong-token")).isFalse();

        service.invalidateSession(ok.session().id());
        assertThat(service.resolveSession(ok.session().id())).isEmpty();

        // 2. 模拟重启：文件已存在时直接复用既有管理员凭据，不覆盖重写
        BootstrapCredentialsManager secondBoot = new BootstrapCredentialsManager(tempInitDir, "ignored-user");
        assertThat(secondBoot.isNewlyGenerated()).isFalse();
        assertThat(secondBoot.getAdminUsername()).isEqualTo("opsadmin");
        assertThat(secondBoot.consumeAdminPassword()).isEqualTo(generatedPassword);
    }

    @Test
    void rejectsExistingCredentialsFileWithBlankAdminPassword(@TempDir Path tempInitDir) throws Exception {
        Path file = tempInitDir.resolve("credentials.properties");
        Files.writeString(file, "admin.username=admin\nadmin.password=\n", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> new BootstrapCredentialsManager(tempInitDir, "admin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("admin.password");
    }

    @Test
    void locksOutIpAfterConfiguredFailedAttemptsAndEnforcesSessionCap(@TempDir Path tempInitDir) throws Exception {
        Path file = tempInitDir.resolve("credentials.properties");
        Files.writeString(file, "admin.username=admin\nadmin.password=StrongTestPass!2026\n", StandardCharsets.UTF_8);

        AuthProperties props = new AuthProperties();
        props.setMaxFailedAttempts(2);
        props.setLockoutMinutes(10);
        props.setMaxSessions(2);

        BootstrapCredentialsManager manager = new BootstrapCredentialsManager(tempInitDir, "admin");
        AdminAuthService service = new AdminAuthService(props, manager);

        assertThat(service.authenticate("admin", "bad1", "192.168.1.50").status())
                .isEqualTo(AuthResult.Status.INVALID_CREDENTIALS);
        AuthResult locked = service.authenticate("admin", "bad2", "192.168.1.50");
        assertThat(locked.status()).isEqualTo(AuthResult.Status.LOCKED_OUT);
        assertThat(locked.retryAfterSeconds()).isPositive();

        // 其他 IP 不受锁定影响
        AdminSession s1 = service.authenticate("admin", "StrongTestPass!2026", "192.168.1.51").session();
        AdminSession s2 = service.authenticate("admin", "StrongTestPass!2026", "192.168.1.51").session();
        AdminSession s3 = service.authenticate("admin", "StrongTestPass!2026", "192.168.1.51").session();
        assertThat(s1).isNotNull();
        assertThat(s2).isNotNull();
        assertThat(s3).isNotNull();
        assertThat(service.activeSessionCount()).isEqualTo(2);
        assertThat(service.resolveSession(s3.id())).isPresent();
    }

    @Test
    void supportsRememberMeExtendedSessionTtlWhileKeepingStandardSessionShort(@TempDir Path tempInitDir) throws Exception {
        Path file = tempInitDir.resolve("credentials.properties");
        Files.writeString(file, "admin.username=admin\nadmin.password=StrongTestPass!2026\n", StandardCharsets.UTF_8);

        AuthProperties props = new AuthProperties();
        props.setSessionTtlMinutes(30);
        props.setRememberMeDays(14);

        BootstrapCredentialsManager manager = new BootstrapCredentialsManager(tempInitDir, "admin");
        AdminAuthService service = new AdminAuthService(props, manager);

        AdminSession standard = service.authenticate("admin", "StrongTestPass!2026", "10.0.0.10", false).session();
        AdminSession remembered = service.authenticate("admin", "StrongTestPass!2026", "10.0.0.11", true).session();

        assertThat(standard).isNotNull();
        assertThat(standard.rememberMe()).isFalse();
        assertThat(remembered).isNotNull();
        assertThat(remembered.rememberMe()).isTrue();
        assertThat(remembered.idleExpiresAt().get()).isAfter(standard.idleExpiresAt().get().plusSeconds(86400 * 10L));
        assertThat(remembered.absoluteExpiresAt()).isAfter(standard.absoluteExpiresAt().plusSeconds(86400 * 10L));
    }

    private Properties loadProps(Path file) throws Exception {
        Properties props = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        return props;
    }
}
