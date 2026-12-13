package com.inspur.beichen.config;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

public final class SchemaGuard {

    private final DataSource dataSource;
    private final List<String> requiredTables;

    public SchemaGuard(DataSource dataSource, List<String> requiredTables) {
        this.dataSource = dataSource;
        this.requiredTables = requiredTables;
    }

    public void check() {
        try (Connection conn = dataSource.getConnection()) {
            for (String table : requiredTables) {
                try (Statement st = conn.createStatement()) {
                    st.executeQuery("SELECT 1 FROM " + table + " WHERE 1=0").close();
                } catch (Exception e) {
                    throw new IllegalStateException("状态库缺少表 " + table + ": " + e.getMessage(), e);
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("状态库连接失败: " + e.getMessage(), e);
        }
    }
}
