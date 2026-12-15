package com.inspur.beichen.config;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** 启动时校验状态库连接与必需表是否存在，缺失则快速失败。 */
public final class SchemaGuard {

    /** 状态库数据源。 */
    private final DataSource dataSource;
    /** 启动必须具备的表名列表。 */
    private final List<String> requiredTables;

    /** 指定数据源与必需表清单。 */
    public SchemaGuard(DataSource dataSource, List<String> requiredTables) {
        this.dataSource = dataSource;
        this.requiredTables = requiredTables;
    }

    /** 逐表执行无数据的 SELECT 探测；连接失败或表缺失均抛出 IllegalStateException。 */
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
