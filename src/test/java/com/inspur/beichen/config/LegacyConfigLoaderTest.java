package com.inspur.beichen.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LegacyConfigLoaderTest {

    @TempDir
    Path tmp;

    @Test
    void loadsNestedSectionsAndDefaults() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                listen: ":8080"
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  driver: mysql
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                auth:
                  enabled: true
                  username: admin
                  password: "sm3:aa:bb"
                  secret: "test-secret"
                agentAuth:
                  enabled: true
                  secret: "agent-secret"
                """);

        LegacyConfig cfg = new LegacyConfigLoader().load(file);

        assertEquals(":8080", cfg.listen());
        assertEquals("http://127.0.0.1:8428", cfg.tsdb().addr());
        assertEquals("/api/v1/query", cfg.tsdb().queryPath());
        assertEquals("/api/v1/query_range", cfg.tsdb().queryRangePath());
        assertEquals("mysql", cfg.database().driver());
        assertTrue(cfg.auth().enabled());
        assertEquals("admin", cfg.auth().username());
        assertEquals("test-secret", cfg.auth().secret());
        assertTrue(cfg.agentAuth().enabled());
        assertEquals("agent-secret", cfg.agentAuth().secret());
        assertEquals("/var/lib/monitor-server", cfg.dataDir());
    }

    @Test
    void loadsDataDir() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                dataDir: "/srv/beichen"
                """);

        LegacyConfig cfg = new LegacyConfigLoader().load(file);

        assertEquals("/srv/beichen", cfg.dataDir());
        assertEquals(java.nio.file.Path.of("/srv/beichen", "reports").toString(), cfg.reportDir());
    }

    @Test
    void loadsReportDir() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                dataDir: "/srv/beichen"
                reportDir: "/srv/reports"
                """);

        LegacyConfig cfg = new LegacyConfigLoader().load(file);

        assertEquals("/srv/reports", cfg.reportDir());
    }

    @Test
    void loadsUpgradeDefaultsAndConfiguredBlock() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                dataDir: "/srv/beichen"
                """);
        LegacyConfig defaults = new LegacyConfigLoader().load(file);
        assertTrue(defaults.upgrade().enabled());
        assertEquals(java.nio.file.Path.of("/srv/beichen", "upgrades").toString(), defaults.upgrade().dir());
        assertEquals("/usr/local/bin", defaults.upgrade().binDir());
        assertEquals(3, defaults.upgrade().backupKeep());
        assertTrue(defaults.upgrade().useSystemd());
        assertEquals("monitor-server.service", defaults.upgrade().service());

        Path configured = tmp.resolve("configured.yaml");
        Files.writeString(configured, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                upgrade:
                  enabled: false
                  dir: "/tmp/upgrades"
                  binDir: "/opt/bin"
                  backupKeep: 5
                  useSystemd: false
                  service: "beichen.service"
                """);
        LegacyConfig cfg = new LegacyConfigLoader().load(configured);
        assertFalse(cfg.upgrade().enabled());
        assertEquals("/tmp/upgrades", cfg.upgrade().dir());
        assertEquals("/opt/bin", cfg.upgrade().binDir());
        assertEquals(5, cfg.upgrade().backupKeep());
        assertFalse(cfg.upgrade().useSystemd());
        assertEquals("beichen.service", cfg.upgrade().service());
    }

    @Test
    void loadsGeoipFileDefaultAndConfiguredOverride() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                dataDir: "/srv/beichen"
                """);
        LegacyConfig defaults = new LegacyConfigLoader().load(file);
        assertEquals(java.nio.file.Path.of("/srv/beichen", "geoip", "ip2region_v4.xdb").toString(),
                defaults.geoipFile());

        Path configured = tmp.resolve("configured-geoip.yaml");
        Files.writeString(configured, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                geoipFile: "/data/geo/custom.xdb"
                """);
        LegacyConfig cfg = new LegacyConfigLoader().load(configured);
        assertEquals("/data/geo/custom.xdb", cfg.geoipFile());
    }

    @Test
    void loadsAuditKeyFileDefaultAndConfiguredOverride() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                """);
        LegacyConfig defaults = new LegacyConfigLoader().load(file);
        assertEquals("/etc/monitor-server/audit.key", defaults.auditKeyFile());

        Path configured = tmp.resolve("configured-audit.yaml");
        Files.writeString(configured, """
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "user:pass@tcp(127.0.0.1:3306)/yingzhao"
                auditKeyFile: "/data/audit.key"
                """);
        LegacyConfig cfg = new LegacyConfigLoader().load(configured);
        assertEquals("/data/audit.key", cfg.auditKeyFile());
    }

    @Test
    void rejectsMissingDatabaseDsn() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, "listen: \":8080\"\ntsdb:\n  addr: http://vm:8428\n");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new LegacyConfigLoader().load(file));
        assertTrue(ex.getMessage().contains("database.dsn"));
    }
}
