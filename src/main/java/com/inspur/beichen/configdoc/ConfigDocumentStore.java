package com.inspur.beichen.configdoc;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 状态库 config_documents 表访问层：按命名空间读写配置文档，使用 version 做乐观锁。 */
@Repository
public class ConfigDocumentStore {

    /**
     * 配置文档记录。
     *
     * @param payload 文档内容（通常是 JSON 信封）
     * @param version 乐观锁版本号
     */
    public record Document(String payload, long version) {
    }

    /** 乐观锁版本冲突异常：插入已存在或更新时版本号不匹配。 */
    public static class VersionConflictException extends RuntimeException {
        /** 以冲突的命名空间构造异常。 */
        public VersionConflictException(String namespace) {
            super("配置文档版本冲突: " + namespace);
        }
    }

    /** 状态库 JdbcTemplate。 */
    private final JdbcTemplate jdbc;

    /** 注入 JdbcTemplate。 */
    public ConfigDocumentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取指定命名空间的文档；不存在返回 null。 */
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

    /** 判断命名空间下是否已有文档。 */
    public boolean exists(String namespace) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM config_documents WHERE namespace = ?", Integer.class, namespace);
        return count != null && count > 0;
    }

    /** 删除指定命名空间的文档。 */
    public void delete(String namespace) {
        jdbc.update("DELETE FROM config_documents WHERE namespace = ?", namespace);
    }

    /**
     * 保存文档并返回新版本号：expectedVersion=0 表示新建（重复插入视为冲突），
     * 否则按版本号条件更新，影响行数为 0 时抛出 VersionConflictException。
     */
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
