package com.muse.connect.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.StorageConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.security.ConfigCryptoService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 基于 Spring JDBC 的 SQLite {@code connector_profile} 仓库。
 * 写入 {@code config_json} 前通过 {@link ConfigCryptoService} 执行 AES-256-GCM 应用层加密，
 * 读取时自动解密并兼容迁移旧版本明文 JSON 记录。
 */
@Repository
public class ConnectorProfileRepository {

    private static final Logger log = LoggerFactory.getLogger(ConnectorProfileRepository.class);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ConfigCryptoService configCryptoService;
    private final RowMapper<ConnectorProfile> rowMapper;

    public ConnectorProfileRepository(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ConfigCryptoService configCryptoService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.configCryptoService = configCryptoService;
        this.rowMapper = (rs, rowNum) -> {
            ConnectorProfile profile = new ConnectorProfile();
            profile.setId(rs.getString(StorageConstants.COL_ID));
            profile.setName(rs.getString(StorageConstants.COL_NAME));
            profile.setType(ConnectorType.valueOf(rs.getString(StorageConstants.COL_TYPE)));
            profile.setAuthMode(AuthMode.valueOf(rs.getString(StorageConstants.COL_AUTH_MODE)));
            profile.setEnabled(rs.getBoolean(StorageConstants.COL_ENABLED));
            profile.setUpdatedAt(rs.getLong(StorageConstants.COL_UPDATED_AT));
            String storedConfig = rs.getString(StorageConstants.COL_CONFIG_JSON);
            String plainJson = configCryptoService.decrypt(profile.getId(), storedConfig);
            try {
                profile.setConfig(objectMapper.readValue(plainJson, ConnectorConfig.class));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(
                        ExceptionMessageConstants.REPO_DESERIALIZE_FAILED_PREFIX + profile.getId(), e);
            }
            return profile;
        };
    }

    /** 启动期自动扫描并加密旧版本遗留的明文 config_json 记录，保证已有数据卷升级即获得静态加密 */
    @PostConstruct
    public int migrateLegacyPlaintextConfigs() {
        List<RawConfigRow> rows = jdbcTemplate.query(
                StorageConstants.SQL_FIND_ALL,
                (rs, rowNum) -> new RawConfigRow(
                        rs.getString(StorageConstants.COL_ID),
                        rs.getString(StorageConstants.COL_NAME),
                        rs.getString(StorageConstants.COL_TYPE),
                        rs.getString(StorageConstants.COL_AUTH_MODE),
                        rs.getBoolean(StorageConstants.COL_ENABLED),
                        rs.getString(StorageConstants.COL_CONFIG_JSON),
                        rs.getLong(StorageConstants.COL_UPDATED_AT)
                )
        );
        int migrated = 0;
        for (RawConfigRow row : rows) {
            if (!configCryptoService.isEncrypted(row.configJson())) {
                String encrypted = configCryptoService.encrypt(row.id(), row.configJson());
                jdbcTemplate.update(
                        StorageConstants.SQL_UPDATE,
                        row.name(),
                        row.type(),
                        row.authMode(),
                        row.enabled(),
                        encrypted,
                        row.updatedAt(),
                        row.id()
                );
                migrated++;
            }
        }
        if (migrated > 0) {
            log.info(LogMessageConstants.CONFIG_PLAINTEXT_MIGRATED_INFO, migrated);
        }
        return migrated;
    }

    public List<ConnectorProfile> findAll() {
        return jdbcTemplate.query(StorageConstants.SQL_FIND_ALL, rowMapper);
    }

    public Optional<ConnectorProfile> findById(String id) {
        List<ConnectorProfile> list = jdbcTemplate.query(StorageConstants.SQL_FIND_BY_ID, rowMapper, id);
        return list.stream().findFirst();
    }

    public ConnectorProfile save(ConnectorProfile profile) {
        String plainJson;
        try {
            plainJson = objectMapper.writeValueAsString(profile.getConfig());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(ExceptionMessageConstants.REPO_INVALID_CONFIG, e);
        }
        String encryptedJson = configCryptoService.encrypt(profile.getId(), plainJson);

        int updated = jdbcTemplate.update(
                StorageConstants.SQL_UPDATE,
                profile.getName(),
                profile.getType().name(),
                profile.getAuthMode().name(),
                profile.isEnabled(),
                encryptedJson,
                profile.getUpdatedAt(),
                profile.getId()
        );
        if (updated == 0) {
            jdbcTemplate.update(
                    StorageConstants.SQL_INSERT,
                    profile.getId(),
                    profile.getName(),
                    profile.getType().name(),
                    profile.getAuthMode().name(),
                    profile.isEnabled(),
                    encryptedJson,
                    profile.getUpdatedAt()
            );
        }
        return profile;
    }

    public boolean deleteById(String id) {
        return jdbcTemplate.update(StorageConstants.SQL_DELETE_BY_ID, id) > 0;
    }

    public long count() {
        Long count = jdbcTemplate.queryForObject(StorageConstants.SQL_COUNT, Long.class);
        return count != null ? count : 0L;
    }

    public long countEnabled() {
        Long count = jdbcTemplate.queryForObject(StorageConstants.SQL_COUNT_ENABLED, Long.class);
        return count != null ? count : 0L;
    }

    public long queryDbDataBytes() {
        try {
            Long bytes = jdbcTemplate.queryForObject(StorageConstants.SQL_QUERY_DB_DATA_BYTES, Long.class);
            return bytes != null ? bytes : 0L;
        } catch (Exception ex) {
            return 0L;
        }
    }

    private record RawConfigRow(
            String id,
            String name,
            String type,
            String authMode,
            boolean enabled,
            String configJson,
            long updatedAt
    ) {}
}
