package com.muse.connect.security;

import com.muse.connect.config.AuthProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.StorageConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Properties;

/**
 * 持久化数据卷管理员初始化凭据管理器（{@code ${muse.data.init-dir}/credentials.properties}）。
 * <p>
 * 仅负责管理员控制台登录凭据的首次自动生成与持久化复用（0600 权限）；
 * 机器中转 API Key 不再自动生成，全部由管理员登录控制台后在 {@code /api-keys} 按最小权限手动签发。
 */
@Component
public class BootstrapCredentialsManager {

    private static final Logger log = LoggerFactory.getLogger(BootstrapCredentialsManager.class);

    private static final int ADMIN_PASSWORD_RANDOM_BYTES = 18;

    private final Path credentialsFile;
    private final String adminUsername;
    private String adminPassword;
    private final boolean newlyGenerated;

    @Autowired
    public BootstrapCredentialsManager(Environment environment, AuthProperties authProperties) {
        this(resolveInitDir(environment), authProperties.getUsername());
    }

    /** 供单元测试直接指定临时初始化目录构造 */
    public BootstrapCredentialsManager(Path initDir, String defaultUsername) {
        Path normalizedDir = initDir.toAbsolutePath().normalize();
        this.credentialsFile = normalizedDir.resolve(StorageConstants.INIT_CREDENTIALS_FILENAME);
        String fallbackUser = StringUtils.hasText(defaultUsername)
                ? defaultUsername.trim()
                : SecurityConstants.DEFAULT_ADMIN_USERNAME;

        LoadedCredentials loaded = loadOrCreate(normalizedDir, this.credentialsFile, fallbackUser);
        this.adminUsername = loaded.username();
        this.adminPassword = loaded.password();
        this.newlyGenerated = loaded.newlyGenerated();
    }

    public Path getCredentialsFilePath() {
        return credentialsFile;
    }

    public String getAdminUsername() {
        return adminUsername;
    }

    public boolean isNewlyGenerated() {
        return newlyGenerated;
    }

    /** 消费管理员明文密码并在内存中立即清除副本 */
    public synchronized String consumeAdminPassword() {
        String value = this.adminPassword;
        this.adminPassword = null;
        return value;
    }

    private LoadedCredentials loadOrCreate(Path initDir, Path filePath, String fallbackUser) {
        try {
            Files.createDirectories(initDir);
            applyPosixPermissionsQuietly(initDir, SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY);

            if (!Files.exists(filePath)) {
                SecureRandom random = new SecureRandom();
                String generatedPassword = randomUrlToken(random, ADMIN_PASSWORD_RANDOM_BYTES);
                String content = SecurityConstants.INIT_CREDENTIALS_HEADER
                        + SecurityConstants.INIT_PROP_ADMIN_USERNAME + "=" + fallbackUser + "\n"
                        + SecurityConstants.INIT_PROP_ADMIN_PASSWORD + "=" + generatedPassword + "\n";

                try {
                    Files.writeString(
                            filePath,
                            content,
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE
                    );
                    applyPosixPermissionsQuietly(filePath, SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY);
                    log.info(LogMessageConstants.INIT_CREDENTIALS_GENERATED_INFO, filePath);
                    return new LoadedCredentials(fallbackUser, generatedPassword, true);
                } catch (FileAlreadyExistsException ignored) {
                    // 并发启动时若文件已由其他进程创建，则直接读取已有文件
                }
            }

            Properties props = new Properties();
            try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
                props.load(reader);
            }

            String username = trimOrEmpty(props.getProperty(SecurityConstants.INIT_PROP_ADMIN_USERNAME));
            if (!StringUtils.hasText(username)) {
                username = fallbackUser;
            }
            String password = trimOrEmpty(props.getProperty(SecurityConstants.INIT_PROP_ADMIN_PASSWORD));
            if (!StringUtils.hasText(password)) {
                throw new IllegalStateException(
                        ExceptionMessageConstants.INIT_CREDENTIALS_PASSWORD_MISSING_PREFIX + filePath);
            }

            log.info(LogMessageConstants.INIT_CREDENTIALS_LOADED_INFO, filePath);
            return new LoadedCredentials(username, password, false);
        } catch (IOException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.INIT_CREDENTIALS_IO_FAILED_PREFIX + filePath, ex);
        }
    }

    private static Path resolveInitDir(Environment environment) {
        String configuredInitDir = environment.getProperty(StorageConstants.PROP_INIT_DIR);
        if (StringUtils.hasText(configuredInitDir)) {
            return Path.of(configuredInitDir.trim());
        }
        String dataDir = environment.getProperty(StorageConstants.PROP_DATA_DIR);
        Path base = StringUtils.hasText(dataDir)
                ? Path.of(dataDir.trim())
                : Path.of(StorageConstants.DEFAULT_DATA_DIR);
        return base.resolve(StorageConstants.INIT_SUBDIR);
    }

    private static String randomUrlToken(SecureRandom random, int numBytes) {
        byte[] buf = new byte[numBytes];
        random.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static String trimOrEmpty(String value) {
        return value == null ? RouteConstants.EMPTY : value.trim();
    }

    private static void applyPosixPermissionsQuietly(Path target, String perms) {
        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 或不支持 POSIX 权限的文件系统自动跳过
        }
    }

    private record LoadedCredentials(String username, String password, boolean newlyGenerated) {}
}
