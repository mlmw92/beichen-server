package com.inspur.beichen.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class BeichenPropertiesTest {

    @Test
    void bindsFromSpringEnvironmentAndAppliesDerivedDefaults() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("beichen.tsdb.addr", "http://vm:8428")
                .withProperty("beichen.database.dsn", "jdbc:h2:mem:beichen")
                .withProperty("beichen.data-dir", "/srv/beichen")
                .withProperty("beichen.auth.enabled", "true")
                .withProperty("beichen.auth.username", "admin")
                .withProperty("beichen.auth.secret", "test-secret")
                .withProperty("beichen.agent-auth.enabled", "true")
                .withProperty("beichen.agent-auth.secret", "agent-secret")
                .withProperty("beichen.log-victoria-logs.addr", "http://vl:9428")
                .withProperty("beichen.log-victoria-logs.max-body-bytes", "1024")
                .withProperty("beichen.upgrade.backup-keep", "5");

        BeichenProperties props = Binder.get(env)
                .bind("beichen", Bindable.of(BeichenProperties.class)).get();
        ServerConfig cfg = props.toServerConfig();

        assertEquals("http://vm:8428", cfg.tsdb().addr());
        assertEquals("http://vm:8428", cfg.tsdb().queryAddr());
        assertEquals("/api/v1/query_range", cfg.tsdb().queryRangePath());
        assertEquals("jdbc:h2:mem:beichen", cfg.database().dsn());
        assertEquals("/srv/beichen", cfg.dataDir());
        assertEquals(java.nio.file.Path.of("/srv/beichen", "reports").toString(), cfg.reportDir());
        assertEquals(java.nio.file.Path.of("/srv/beichen", "upgrades").toString(), cfg.upgrade().dir());
        assertEquals(java.nio.file.Path.of("/srv/beichen", "geoip", "ip2region_v4.xdb").toString(),
                cfg.geoipFile());
        assertTrue(cfg.auth().enabled());
        assertEquals("test-secret", cfg.auth().secret());
        assertTrue(cfg.agentAuth().enabled());
        assertEquals("agent-secret", cfg.agentAuth().secret());
        assertEquals("http://vl:9428", cfg.logVictoriaLogs().addr());
        assertEquals(1024, cfg.logVictoriaLogs().maxBodyBytes());
        assertEquals(5, cfg.upgrade().backupKeep());
        assertEquals("/etc/monitor-server/audit.key", cfg.auditKeyFile());
    }

    @Test
    void rejectsMissingDatabaseDsn() {
        BeichenProperties props = new BeichenProperties();
        props.getTsdb().setAddr("http://vm:8428");

        IllegalStateException ex = assertThrows(IllegalStateException.class, props::toServerConfig);
        assertTrue(ex.getMessage().contains("beichen.database.dsn"));
    }

    @Test
    void rejectsMissingTsdbAddr() {
        BeichenProperties props = new BeichenProperties();
        props.getDatabase().setDsn("jdbc:h2:mem:beichen");

        IllegalStateException ex = assertThrows(IllegalStateException.class, props::toServerConfig);
        assertTrue(ex.getMessage().contains("beichen.tsdb.addr"));
    }
}
