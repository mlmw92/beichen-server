package com.inspur.beichen.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SchemaGuardTest {

    @Test
    void passesWhenRequiredTablesExist() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:schema_ok;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE nodes(hostname VARCHAR(255) PRIMARY KEY)");
            s.execute("CREATE TABLE node_groups(name VARCHAR(128) PRIMARY KEY)");
        }
        assertDoesNotThrow(() -> new SchemaGuard(ds, List.of("nodes", "node_groups")).check());
    }

    @Test
    void failsWhenTableMissing() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:schema_missing;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE nodes(hostname VARCHAR(255) PRIMARY KEY)");
        }
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new SchemaGuard(ds, List.of("nodes", "node_groups")).check());
        assert ex.getMessage().contains("node_groups");
    }
}
