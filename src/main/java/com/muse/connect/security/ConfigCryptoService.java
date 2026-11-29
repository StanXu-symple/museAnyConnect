package com.muse.connect.security;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.StorageConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * 连接器配置静态落盘加密服务（AES-256-GCM，零外部依赖）。
 * <p>
 * 设计要点：
 * 1) 独立主加密密钥存放在持久化数据卷 {@code ${muse.data.init-dir}/master.key}（0600 权限），
 *    与 {@code credentials.properties} 分离，避免用户删除登录凭据重置密码时误删数据库解密主密钥；
 * 2) 每条记录写入时生成独立 96-bit 随机 IV，并将 {@code profileId} 绑定为 GCM 认证附加数据（AAD），
 *    同时提供机密性、完整性保护与防跨行密文替换；
 * 3) 读取时自动兼容旧版明文 JSON（向后兼容已有数据卷），并配合仓库在启动期自动迁移加密。
 */
@Service
public class ConfigCryptoService {

    private static final Logger log = LoggerFactory.getLogger(ConfigCryptoService.class);

    private static final int AES_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final SecureRandom secureRandom = new SecureRandom();
    private final Path masterKeyFile;
    private final SecretKey masterKey;

    @Autowired
    public ConfigCryptoService(Environment environment) {
        this(resolveInitDir(environment));
    }

    /** 供单元测试直接指定临时目录构造 */
    public ConfigCryptoService(Path initDir) {
        Path normalizedDir = initDir.toAbsolutePath().normalize();
        this.masterKeyFile = normalizedDir.resolve(StorageConstants.INIT_MASTER_KEY_FILENAME);
        this.masterKey = loadOrCreateMasterKey(normalizedDir, this.masterKeyFile);
    }

    public Path getMasterKeyFilePath() {
        return masterKeyFile;
    }

    /** 判断落盘字段是否已为本服务加密格式 */
    public boolean isEncrypted(String storedValue) {
        return storedValue != null && storedValue.startsWith(SecurityConstants.CONFIG_CRYPTO_PREFIX);
    }

    /** 使用 AES-256-GCM 加密连接器 JSON 字符串，并绑定 profileId 作为 AAD */
    public String encrypt(String profileId, String plaintextJson) {
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(SecurityConstants.CONFIG_CRYPTO_CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (StringUtils.hasText(profileId)) {
                cipher.updateAAD(profileId.getBytes(StandardCharsets.UTF_8));
            }
            byte[] cipherText = cipher.doFinal(plaintextJson.getBytes(StandardCharsets.UTF_8));

            Base64.Encoder encoder = Base64.getEncoder();
            return SecurityConstants.CONFIG_CRYPTO_PREFIX
                    + encoder.encodeToString(iv)
                    + SecurityConstants.CONFIG_CRYPTO_DELIMITER
                    + encoder.encodeToString(cipherText);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.CONFIG_ENCRYPT_FAILED_PREFIX + profileId, ex);
        }
    }

    /**
     * 解密连接器配置字段；若为旧版本未加密的明文 JSON（不以 {@code enc:v1:} 开头），直接原样返回以兼容平滑升级。
     */
    public String decrypt(String profileId, String storedValue) {
        if (!isEncrypted(storedValue)) {
            return storedValue;
        }
        try {
            String payload = storedValue.substring(SecurityConstants.CONFIG_CRYPTO_PREFIX.length());
            int sepIdx = payload.indexOf(SecurityConstants.CONFIG_CRYPTO_DELIMITER);
            if (sepIdx <= 0 || sepIdx >= payload.length() - 1) {
                throw new IllegalStateException(ExceptionMessageConstants.CONFIG_DECRYPT_FAILED_PREFIX + profileId);
            }

            Base64.Decoder decoder = Base64.getDecoder();
            byte[] iv = decoder.decode(payload.substring(0, sepIdx));
            byte[] cipherText = decoder.decode(payload.substring(sepIdx + 1));
            if (iv.length != GCM_IV_BYTES) {
                throw new IllegalStateException(ExceptionMessageConstants.CONFIG_DECRYPT_FAILED_PREFIX + profileId);
            }

            Cipher cipher = Cipher.getInstance(SecurityConstants.CONFIG_CRYPTO_CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (StringUtils.hasText(profileId)) {
                cipher.updateAAD(profileId.getBytes(StandardCharsets.UTF_8));
            }
            byte[] plainBytes = cipher.doFinal(cipherText);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | GeneralSecurityException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.CONFIG_DECRYPT_FAILED_PREFIX + profileId, ex);
        }
    }

    private SecretKey loadOrCreateMasterKey(Path initDir, Path keyFile) {
        try {
            Files.createDirectories(initDir);
            applyPosixPermissionsQuietly(initDir, SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY);

            if (!Files.exists(keyFile)) {
                byte[] keyBytes = new byte[AES_KEY_BYTES];
                secureRandom.nextBytes(keyBytes);
                String encoded = Base64.getEncoder().encodeToString(keyBytes);
                String content = SecurityConstants.MASTER_KEY_HEADER + encoded + "\n";
                try {
                    Files.writeString(
                            keyFile,
                            content,
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE
                    );
                    applyPosixPermissionsQuietly(keyFile, SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY);
                    log.info(LogMessageConstants.MASTER_KEY_GENERATED_INFO, keyFile);
                    return new SecretKeySpec(keyBytes, SecurityConstants.CONFIG_CRYPTO_KEY_ALGORITHM);
                } catch (FileAlreadyExistsException ignored) {
                    // 并发启动时若文件已由其他进程创建，则直接读取已有主密钥
                }
            }

            List<String> lines = Files.readAllLines(keyFile, StandardCharsets.UTF_8);
            String encodedKey = lines.stream()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .findFirst()
                    .orElse("");
            byte[] keyBytes = Base64.getDecoder().decode(encodedKey);
            if (keyBytes.length != AES_KEY_BYTES) {
                throw new IllegalStateException(ExceptionMessageConstants.MASTER_KEY_INVALID_PREFIX + keyFile);
            }
            applyPosixPermissionsQuietly(keyFile, SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY);
            log.info(LogMessageConstants.MASTER_KEY_LOADED_INFO, keyFile);
            return new SecretKeySpec(keyBytes, SecurityConstants.CONFIG_CRYPTO_KEY_ALGORITHM);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.MASTER_KEY_INVALID_PREFIX + keyFile, ex);
        } catch (IOException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.MASTER_KEY_IO_FAILED_PREFIX + keyFile, ex);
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

    private static void applyPosixPermissionsQuietly(Path target, String perms) {
        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统自动跳过
        }
    }
}
