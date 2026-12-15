package com.inspur.beichen.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;

/** 状态库（关系库）配置：创建 HikariCP 连接池、JdbcTemplate，并在启动时校验表结构。 */
@Configuration
public class StateDbConfig {

    /** 根据 database 配置创建连接池；最小空闲连接数不超过最大连接数。 */
    @Bean(destroyMethod = "close")
    public DataSource dataSource(LegacyConfig cfg) {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(JdbcUrl.fromGoDsn(cfg.database().driver(), cfg.database().dsn()));
        hikari.setMaximumPoolSize(cfg.database().maxOpenConns());
        hikari.setMinimumIdle(Math.min(cfg.database().maxIdleConns(), cfg.database().maxOpenConns()));
        hikari.setMaxLifetime(cfg.database().connMaxLifetimeSeconds() * 1000L);
        hikari.setPoolName("beichen-state");
        return new HikariDataSource(hikari);
    }

    /** 基于连接池创建 Spring JdbcTemplate。 */
    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /** 启动时执行表结构守卫，缺少必需表则中止启动。 */
    @Bean
    public ApplicationRunner schemaGuard(DataSource dataSource) {
        return args -> new SchemaGuard(dataSource, List.of(
                "nodes", "node_groups", "config_documents",
                "audit_events", "audit_chain",
                "ops_tasks", "ops_meta", "ops_caps",
                "asset_types", "assets", "asset_attrs", "asset_ignored", "asset_seen",
                "alert_acks"
        )).check();
    }
}
