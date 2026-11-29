package com.muse.connect.config;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.StorageConstants;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * 在 HikariCP/SQLite 打开数据库文件之前，确保持久化数据卷下的全部子目录（init / sqlite / logs）均已创建，
 * 并统一收紧目录 POSIX 权限为 0700（仅运行用户可进入与读写），防止宿主机其他本地用户读取数据库或日志。
 */
@Component
public class DataDirectoryInitializer implements BeanFactoryPostProcessor, EnvironmentAware {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (environment == null) {
            return;
        }
        createAndHardenDirectory(environment.getProperty(StorageConstants.PROP_DATA_DIR));
        createAndHardenDirectory(environment.getProperty(StorageConstants.PROP_INIT_DIR));
        createAndHardenDirectory(environment.getProperty(StorageConstants.PROP_SQLITE_DIR));
        createAndHardenDirectory(environment.getProperty(StorageConstants.PROP_LOG_DIR));

        Path sqliteDbFile = resolveSqliteFilePath(environment.getProperty(StorageConstants.PROP_DATASOURCE_URL));
        if (sqliteDbFile != null) {
            Path parent = sqliteDbFile.getParent();
            if (parent != null) {
                createAndHardenDirectory(parent);
            }
            hardenFileIfExists(sqliteDbFile);
            hardenFileIfExists(Path.of(sqliteDbFile + StorageConstants.SQLITE_WAL_SUFFIX));
            hardenFileIfExists(Path.of(sqliteDbFile + StorageConstants.SQLITE_SHM_SUFFIX));
        }
    }

    /** 从 SQLite JDBC URL 提取本地数据库文件路径（内存库返回 null） */
    public static Path resolveSqliteFilePath(String jdbcUrl) {
        if (!StringUtils.hasText(jdbcUrl) || !jdbcUrl.startsWith(StorageConstants.SQLITE_JDBC_PREFIX)) {
            return null;
        }
        String target = jdbcUrl.substring(StorageConstants.SQLITE_JDBC_PREFIX.length());
        int queryIdx = target.indexOf('?');
        if (queryIdx >= 0) {
            target = target.substring(0, queryIdx);
        }
        if (target.isBlank()
                || StorageConstants.SQLITE_MEMORY_TARGET.equals(target)
                || target.startsWith(StorageConstants.SQLITE_FILE_MEMORY_PREFIX)) {
            return null;
        }
        if (target.startsWith(StorageConstants.SQLITE_FILE_PREFIX)) {
            target = target.substring(StorageConstants.SQLITE_FILE_PREFIX.length());
        }
        return Path.of(target).toAbsolutePath().normalize();
    }

    /** 收紧单个文件 POSIX 权限为 0600（仅运行用户可读写） */
    public static void hardenFileIfExists(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(SecurityConstants.POSIX_PERM_FILE_OWNER_ONLY));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统自动跳过
        }
    }

    /** 收紧单个目录 POSIX 权限为 0700（仅运行用户可访问） */
    public static void hardenDirectoryIfExists(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(SecurityConstants.POSIX_PERM_DIR_OWNER_ONLY));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统自动跳过
        }
    }

    private void createAndHardenDirectory(String dir) {
        if (StringUtils.hasText(dir)) {
            createAndHardenDirectory(Path.of(dir.trim()).toAbsolutePath().normalize());
        }
    }

    private void createAndHardenDirectory(Path path) {
        try {
            Files.createDirectories(path);
        } catch (IOException ex) {
            throw new IllegalStateException(ExceptionMessageConstants.DATA_DIR_CREATE_FAILED_PREFIX + path, ex);
        }
        hardenDirectoryIfExists(path);
    }
}
