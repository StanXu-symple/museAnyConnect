package com.muse.connect.repository;

import com.muse.connect.constant.StorageConstants;
import com.muse.connect.model.ApiKeyRecord;
import com.muse.connect.model.ApiKeyScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * 基于 Spring JDBC 的 SQLite {@code api_key} 核心配置仓库。
 * 仅持久化密钥摘要与访问策略配置，不写入任何明文密钥或调用日志。
 */
@Repository
public class ApiKeyRepository {

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<ApiKeyRecord> rowMapper = this::mapRow;

    public ApiKeyRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<ApiKeyRecord> findAll() {
        return jdbcTemplate.query(StorageConstants.SQL_API_KEY_FIND_ALL, rowMapper);
    }

    public Optional<ApiKeyRecord> findById(String id) {
        List<ApiKeyRecord> list = jdbcTemplate.query(StorageConstants.SQL_API_KEY_FIND_BY_ID, rowMapper, id);
        return list.stream().findFirst();
    }

    public ApiKeyRecord insert(ApiKeyRecord record) {
        jdbcTemplate.update(
                StorageConstants.SQL_API_KEY_INSERT,
                record.getId(),
                record.getName(),
                record.getKeyPrefix(),
                record.getSaltB64(),
                record.getSecretHashB64(),
                ApiKeyScope.toCsv(record.getScopes()),
                ApiKeyRecord.toIdCsv(record.getAllowedProfileIds()),
                record.getAllowedCidrs(),
                record.getRateLimitRpm(),
                record.getExpiresAt(),
                record.getRevokedAt(),
                record.getRotatedFromId(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
        return record;
    }

    public boolean updateLifecycle(String id, Long expiresAt, Long revokedAt, long updatedAt) {
        return jdbcTemplate.update(
                StorageConstants.SQL_API_KEY_UPDATE_LIFECYCLE,
                expiresAt,
                revokedAt,
                updatedAt,
                id
        ) > 0;
    }

    public boolean deleteById(String id) {
        return jdbcTemplate.update(StorageConstants.SQL_API_KEY_DELETE_BY_ID, id) > 0;
    }

    private ApiKeyRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        ApiKeyRecord record = new ApiKeyRecord();
        record.setId(rs.getString(StorageConstants.COL_ID));
        record.setName(rs.getString(StorageConstants.COL_NAME));
        record.setKeyPrefix(rs.getString(StorageConstants.COL_KEY_PREFIX));
        record.setSaltB64(rs.getString(StorageConstants.COL_SALT_B64));
        record.setSecretHashB64(rs.getString(StorageConstants.COL_SECRET_HASH_B64));
        record.setScopes(ApiKeyScope.parseCsv(rs.getString(StorageConstants.COL_SCOPES)));
        record.setAllowedProfileIds(ApiKeyRecord.parseIdCsv(rs.getString(StorageConstants.COL_ALLOWED_PROFILE_IDS)));
        record.setAllowedCidrs(rs.getString(StorageConstants.COL_ALLOWED_CIDRS));
        record.setRateLimitRpm(rs.getInt(StorageConstants.COL_RATE_LIMIT_RPM));
        record.setExpiresAt(readNullableLong(rs, StorageConstants.COL_EXPIRES_AT));
        record.setRevokedAt(readNullableLong(rs, StorageConstants.COL_REVOKED_AT));
        record.setRotatedFromId(rs.getString(StorageConstants.COL_ROTATED_FROM_ID));
        record.setCreatedAt(rs.getLong(StorageConstants.COL_CREATED_AT));
        record.setUpdatedAt(rs.getLong(StorageConstants.COL_UPDATED_AT));
        return record;
    }

    private Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
