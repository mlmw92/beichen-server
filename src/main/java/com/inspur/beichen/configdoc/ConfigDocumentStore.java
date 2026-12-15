package com.inspur.beichen.configdoc;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ConfigDocumentStore {

    public record Document(String payload, long version) {
    }

    public static class VersionConflictException extends RuntimeException {
        public VersionConflictException(String namespace) {
            super("配置文档版本冲突: " + namespace);
        }
    }

    private final JdbcTemplate jdbc;

    public ConfigDocumentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Document load(String namespace) {
        try {
            return jdbc.queryForObject(
                    "SELECT payload, version FROM config_documents WHERE namespace = ?",
                    (rs, i) -> new Document(rs.getString(1), rs.getLong(2)),
                    namespace);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    public boolean exists(String namespace) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM config_documents WHERE namespace = ?", Integer.class, namespace);
        return count != null && count > 0;
    }

    public void delete(String namespace) {
        jdbc.update("DELETE FROM config_documents WHERE namespace = ?", namespace);
    }

    public long save(String namespace, String payload, long expectedVersion, String updatedBy) {
        long now = System.currentTimeMillis();
        if (expectedVersion == 0) {
            try {
                jdbc.update("""
                        INSERT INTO config_documents(namespace, version, payload, updated_at, updated_by)
                        VALUES(?, 1, ?, ?, ?)
                        """, namespace, payload, now, updatedBy == null ? "" : updatedBy);
                return 1;
            } catch (DuplicateKeyException e) {
                throw new VersionConflictException(namespace);
            }
        }
        int updated = jdbc.update("""
                UPDATE config_documents SET version = version + 1, payload = ?, updated_at = ?, updated_by = ?
                WHERE namespace = ? AND version = ?
                """, payload, now, updatedBy == null ? "" : updatedBy, namespace, expectedVersion);
        if (updated == 0) {
            throw new VersionConflictException(namespace);
        }
        return expectedVersion + 1;
    }
}
