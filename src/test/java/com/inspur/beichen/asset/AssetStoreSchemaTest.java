package com.inspur.beichen.asset;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 存量库缺少资产变更/关系表时，AssetStore 启动时自行补齐。 */
class AssetStoreSchemaTest {

    @Test
    void createsImpactTablesWhenMissing() {
        String name = "beichen_schema_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE", "", ""));
        jdbc.execute("CREATE TABLE assets(id BIGINT AUTO_INCREMENT PRIMARY KEY, type_key VARCHAR(64), "
                + "natural_key VARCHAR(255), name VARCHAR(255), node VARCHAR(255), "
                + "created_at BIGINT, updated_at BIGINT)");

        new AssetStore(jdbc);

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE LOWER(table_name)='asset_changes'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE LOWER(table_name)='asset_links'
                """, Integer.class));
    }
}
