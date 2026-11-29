package com.muse.connect.config;

import com.muse.connect.constant.StorageConstants;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * 在 Spring 上下文完成初始化（SQLite 数据库文件与日志文件已打开/创建）后，
 * 立即收紧数据库主文件、WAL/SHM 附属文件及日志文件的 POSIX 权限为 0600，防止默认 umask 导致宿主机其他用户可读。
 */
@Component
public class DataFilePermissionHardener {

    private final Environment environment;

    public DataFilePermissionHardener(Environment environment) {
        this.environment = environment;
    }

    @EventListener(ContextRefreshedEvent.class)
    public void hardenDataFilesOnStartup() {
        hardenDirectoryAndFiles(environment.getProperty(StorageConstants.PROP_INIT_DIR));
        hardenDirectoryAndFiles(environment.getProperty(StorageConstants.PROP_SQLITE_DIR));
        hardenDirectoryAndFiles(environment.getProperty(StorageConstants.PROP_LOG_DIR));

        Path sqliteDbFile = DataDirectoryInitializer.resolveSqliteFilePath(
                environment.getProperty(StorageConstants.PROP_DATASOURCE_URL)
        );
        if (sqliteDbFile != null) {
            DataDirectoryInitializer.hardenDirectoryIfExists(sqliteDbFile.getParent());
            DataDirectoryInitializer.hardenFileIfExists(sqliteDbFile);
            DataDirectoryInitializer.hardenFileIfExists(Path.of(sqliteDbFile + StorageConstants.SQLITE_WAL_SUFFIX));
            DataDirectoryInitializer.hardenFileIfExists(Path.of(sqliteDbFile + StorageConstants.SQLITE_SHM_SUFFIX));
        }
    }

    private void hardenDirectoryAndFiles(String dirProp) {
        if (!StringUtils.hasText(dirProp)) {
            return;
        }
        Path dir = Path.of(dirProp.trim()).toAbsolutePath().normalize();
        DataDirectoryInitializer.hardenDirectoryIfExists(dir);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            entries.filter(Files::isRegularFile).forEach(DataDirectoryInitializer::hardenFileIfExists);
        } catch (IOException ignored) {
            // 忽略目录列举权限异常
        }
    }
}
