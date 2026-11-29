package com.muse.connect;

import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.security.BootstrapCredentialsManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 集成测试辅助工具：从数据卷初始化目录中的 {@code credentials.properties} 读取自动生成的管理员与初始 API Key 凭据。
 */
final class TestCredentialsHelper {

    private TestCredentialsHelper() {
    }

    static Credentials read(BootstrapCredentialsManager manager) {
        return read(manager.getCredentialsFilePath());
    }

    static Credentials read(Path filePath) {
        Properties props = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException ex) {
            throw new IllegalStateException("读取测试初始化凭据文件失败: " + filePath, ex);
        }
        return new Credentials(
                props.getProperty(SecurityConstants.INIT_PROP_ADMIN_USERNAME, "").trim(),
                props.getProperty(SecurityConstants.INIT_PROP_ADMIN_PASSWORD, "").trim(),
                props.getProperty(SecurityConstants.INIT_PROP_RELAY_API_KEY, "").trim()
        );
    }

    record Credentials(String username, String password, String apiKey) {}
}
