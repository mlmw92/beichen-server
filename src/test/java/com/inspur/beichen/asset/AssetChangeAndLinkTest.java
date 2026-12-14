package com.inspur.beichen.asset;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.ingest.ReportPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 资产变更与关系必须由发现链路真实产生：影响面接口的「近期变更」和「关系邻域」
 * 依赖这两张表有数据，否则功能只在测试用手工插入时成立。
 */
class AssetChangeAndLinkTest {

    private JdbcTemplate jdbc;
    private AssetStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        store = new AssetStore(jdbc);
    }

    private List<Map<String, Object>> changes(long assetId) {
        return jdbc.queryForList(
                "SELECT field, old_value, new_value, kind, source FROM asset_changes WHERE asset_id=? ORDER BY id",
                assetId);
    }

    @Test
    void initialImportRecordsOneChange() {
        Asset host = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));

        List<Map<String, Object>> rows = changes(host.id);
        assertEquals(1, rows.size(), "首次建档只写一条汇总记录，不产生逐字段噪声");
        assertEquals("asset", rows.get(0).get("field"));
        assertEquals("", rows.get(0).get("old_value"));
        assertEquals("web-01", rows.get(0).get("new_value"));
        assertEquals("initial", rows.get(0).get("kind"));
    }

    @Test
    void unchangedReportRecordsNoChange() {
        Map<String, String> attrs = Map.of("ip", "10.0.0.1", "os", "linux");
        Asset host = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", attrs);
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", attrs);

        assertEquals(1, changes(host.id).size(), "值没变时不写变更记录");
    }

    @Test
    void changedAttrRecordsUpdateWithOldAndNew() {
        Asset host = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.2"));

        List<Map<String, Object>> rows = changes(host.id);
        assertEquals(2, rows.size());
        Map<String, Object> update = rows.get(1);
        assertEquals("ip", update.get("field"));
        assertEquals("10.0.0.1", update.get("old_value"));
        assertEquals("10.0.0.2", update.get("new_value"));
        assertEquals("update", update.get("kind"));
    }

    @Test
    void caseOnlyDifferenceIsNotAChange() {
        Asset host = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "Web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));

        assertEquals(1, changes(host.id).size(), "仅大小写不同不算变更");
    }

    @Test
    void discoveryLinksMiddlewareInstanceToHost() {
        ReportPayload payload = new ReportPayload();
        payload.node = "web-01";
        payload.ip = "10.0.0.11";
        ReportPayload.MySQLInstance mysql = new ReportPayload.MySQLInstance();
        mysql.instance = "127.0.0.1:3306";
        mysql.name = "mysql";
        payload.mysqlInstances = List.of(mysql);

        new AssetDiscovery(store).discover(payload);

        Long hostId = store.findId(AssetStore.TYPE_HOST, "web-01");
        Long instId = store.findId(AssetStore.TYPE_MIDDLEWARE, "mysql:127.0.0.1:3306");
        assertNotNull(hostId);
        assertNotNull(instId);

        List<Map<String, Object>> links = jdbc.queryForList(
                "SELECT from_id, to_id, kind, source FROM asset_links");
        assertEquals(1, links.size(), "实例应建立一条 runs_on 关系");
        assertEquals(instId, ((Number) links.get(0).get("from_id")).longValue());
        assertEquals(hostId, ((Number) links.get(0).get("to_id")).longValue());
        assertEquals("runs_on", links.get(0).get("kind"));
        assertEquals("discovery", links.get(0).get("source"));
    }

    @Test
    void repeatDiscoveryDoesNotDuplicateLink() {
        ReportPayload payload = new ReportPayload();
        payload.node = "web-01";
        ReportPayload.MySQLInstance mysql = new ReportPayload.MySQLInstance();
        mysql.instance = "127.0.0.1:3306";
        payload.mysqlInstances = List.of(mysql);

        AssetDiscovery discovery = new AssetDiscovery(store);
        discovery.discover(payload);
        discovery.discover(payload);

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM asset_links", Integer.class));
    }
}
