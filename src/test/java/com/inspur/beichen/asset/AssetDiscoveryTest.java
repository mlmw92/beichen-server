package com.inspur.beichen.asset;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.ingest.ReportPayload;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssetDiscoveryTest {

    @Test
    void hostAndMysqlNaturalKeysAreIdempotent() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AssetStore store = new AssetStore(jdbc);
        AssetDiscovery discovery = new AssetDiscovery(store);
        ReportPayload p = report();

        discovery.discover(p);
        discovery.discover(p);

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM assets WHERE type_key='host'", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM assets WHERE type_key='middleware-instance'", Integer.class));
        Asset host = store.findId(AssetStore.TYPE_HOST, "h1") == null ? null : store.get(store.findId(AssetStore.TYPE_HOST, "h1"));
        assertNotNull(host);
        assertEquals("10.0.0.1", host.attrs.get("ip"));
        assertEquals("prod", host.attrs.get("group"));
    }

    @Test
    void manualAttrsWinOverDiscovery() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AssetStore store = new AssetStore(jdbc);
        AssetDiscovery discovery = new AssetDiscovery(store);
        discovery.discover(report());
        long id = store.findId(AssetStore.TYPE_HOST, "h1");
        jdbc.update("INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at) VALUES(?,?,?,?,?)",
                id, "owner", "张工", "manual", System.currentTimeMillis());

        ReportPayload changed = report();
        changed.ip = "10.0.0.99";
        changed.labels = Map.of("owner", "自动发现");
        discovery.discover(changed);

        Asset host = store.get(id);
        assertEquals("10.0.0.99", host.attrs.get("ip"));
        assertEquals("张工", host.attrs.get("owner"));
    }

    @Test
    void ignoreAndRestoreChangesVisibility() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AssetStore store = new AssetStore(jdbc);
        AssetDiscovery discovery = new AssetDiscovery(store);
        discovery.discover(report());
        long id = store.findId(AssetStore.TYPE_HOST, "h1");

        assertEquals(2, store.list(null, null, 100, false).size());
        store.ignore(id, "已下线", "admin");
        assertEquals(1, store.list(null, null, 100, false).size());
        assertEquals(2, store.list(null, null, 100, true).size());
        assertTrue(store.get(id).ignored);
        store.restore(id);
        assertFalse(store.get(id).ignored);
    }

    @Test
    void hostFailureDoesNotBlockMiddlewareDiscovery() {
        AssetStore store = mock(AssetStore.class);
        doThrow(new RuntimeException("db down")).when(store).upsertDiscovered(
                eq(AssetStore.TYPE_HOST), anyString(), anyString(), anyString(), any());
        AssetDiscovery discovery = new AssetDiscovery(store);

        discovery.discover(report());

        verify(store).upsertDiscovered(eq(AssetStore.TYPE_MIDDLEWARE),
                eq("mysql:10.0.0.2:3306"), anyString(), eq("h1"), any());
    }

    private static ReportPayload report() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.ip = "10.0.0.1";
        p.os = "linux";
        p.arch = "amd64";
        p.group = "prod";
        p.mysqlInstances = List.of(mysql());
        return p;
    }

    private static ReportPayload.MySQLInstance mysql() {
        ReportPayload.MySQLInstance m = new ReportPayload.MySQLInstance();
        m.instance = "10.0.0.2:3306";
        m.name = "主库";
        m.up = true;
        return m;
    }
}
