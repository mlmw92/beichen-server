package com.inspur.beichen.asset;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.inspect.InspectStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 资产台账增强（第 1 批）存储层测试：筛选、统计、标签、人工维护、彻底删除与类型模型。
 */
class AssetLedgerStoreTest {

    private JdbcTemplate jdbc;
    private AssetStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        store = new AssetStore(jdbc);
    }

    /** 构造一个查询条件，默认按全局范围。 */
    private static AssetStore.AssetFilter filter() {
        return new AssetStore.AssetFilter();
    }

    @Test
    void filterStatusSourceOwnerConflictAndIgnoredShareOneWhere() {
        long now = System.currentTimeMillis();
        Asset online = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "label.biz", "pay"));
        Asset missing = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-01",
                Map.of("ip", "10.0.0.2", "label.biz", "risk"));
        Asset archived = store.createManual(AssetStore.TYPE_HOST, "manual-01", "机房设备", "web-02",
                Map.of("owner", "alice"), "tester", "req-1");
        Asset ignored = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-02",
                Map.of("ip", "10.0.0.3"));

        jdbc.update("INSERT INTO asset_seen(asset_id, last_seen_at) VALUES(?,?) "
                + "ON DUPLICATE KEY UPDATE last_seen_at=VALUES(last_seen_at)", missing.id, now - 3_600_000L);
        // web-01 同时有人工 owner 与采集 ip 的人工覆盖（冲突）
        jdbc.update("INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by) "
                + "VALUES(?,?,?,?,?,?)", online.id, "owner", "bob", "manual", now, "tester");
        jdbc.update("INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by) "
                + "VALUES(?,?,?,?,?,?)", online.id, "ip", "10.0.0.9", "manual", now, "tester");
        store.ignore(ignored.id, "已下线", "admin");

        long staleBefore = now - 1_800_000L;
        AssetStore.AssetFilter all = filter();
        all.staleBefore = staleBefore;
        assertEquals(3, store.countFiltered(all), "默认排除已忽略与短命类型");
        List<Asset> listed = store.listFiltered(all);
        assertEquals(List.of("manual-01", "web-01", "web-02"),
                listed.stream().map(a -> a.naturalKey).toList(), "按类型 + 自然键稳定排序");

        AssetStore.AssetFilter missingFilter = filter();
        missingFilter.staleBefore = staleBefore;
        missingFilter.status = "missing";
        assertEquals(1, store.countFiltered(missingFilter));
        assertEquals("web-02", store.listFiltered(missingFilter).get(0).naturalKey);

        AssetStore.AssetFilter onlineFilter = filter();
        onlineFilter.staleBefore = staleBefore;
        onlineFilter.status = "online";
        assertEquals("web-01", store.listFiltered(onlineFilter).get(0).naturalKey);

        AssetStore.AssetFilter archivedFilter = filter();
        archivedFilter.staleBefore = staleBefore;
        archivedFilter.status = "archived";
        assertEquals("manual-01", store.listFiltered(archivedFilter).get(0).naturalKey);

        AssetStore.AssetFilter sourceFilter = filter();
        sourceFilter.staleBefore = staleBefore;
        sourceFilter.source = "mixed";
        assertEquals("web-01", store.listFiltered(sourceFilter).get(0).naturalKey);

        AssetStore.AssetFilter ownerMissing = filter();
        ownerMissing.staleBefore = staleBefore;
        ownerMissing.ownerMissing = true;
        assertEquals(1, store.countFiltered(ownerMissing), "只有 web-02 没有人工责任人");
        assertEquals("web-02", store.listFiltered(ownerMissing).get(0).naturalKey);

        AssetStore.AssetFilter conflict = filter();
        conflict.staleBefore = staleBefore;
        conflict.conflict = true;
        assertEquals("web-01", store.listFiltered(conflict).get(0).naturalKey);

        AssetStore.AssetFilter onlyIgnored = filter();
        onlyIgnored.staleBefore = staleBefore;
        onlyIgnored.ignored = "only";
        assertEquals("web-03", store.listFiltered(onlyIgnored).get(0).naturalKey);

        AssetStore.AssetFilter withIgnored = filter();
        withIgnored.staleBefore = staleBefore;
        withIgnored.ignored = "with";
        assertEquals(4, store.countFiltered(withIgnored));

        AssetStore.AssetFilter label = filter();
        label.staleBefore = staleBefore;
        label.label = "biz:pay";
        assertEquals("web-01", store.listFiltered(label).get(0).naturalKey);
        assertNotNull(archived);

        // 分页：总数不受 limit/offset 影响
        AssetStore.AssetFilter page = filter();
        page.staleBefore = staleBefore;
        page.limit = 1;
        page.offset = 1;
        assertEquals(1, store.listFiltered(page).size());
        assertEquals(3, store.countFiltered(page));
    }

    @Test
    void statsAndScopeSelectorsArePushedDownAndFailClosed() {
        long now = System.currentTimeMillis();
        Asset a = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "label.biz", "pay"));
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("ip", "10.0.0.2", "label.biz", "risk"));
        Asset ignored = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-01",
                Map.of("label.biz", "pay"));
        store.ignore(ignored.id, "test", "admin");
        jdbc.update("INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by) "
                + "VALUES(?,?,?,?,?,?)", a.id, "owner", "alice", "manual", now, "tester");

        AssetStore.AssetFilter scope = filter();
        scope.staleBefore = now - 1_800_000L;
        scope.nodes = List.of("web-01");
        scope.labelSelectors = List.of(new AssetStore.LabelSelector("biz", "pay"));
        AssetStore.Stats stats = store.stats(scope, now - 7L * 24 * 3600 * 1000);
        assertEquals(1, stats.total());
        assertEquals(0, stats.noOwner());
        assertEquals(1, stats.ignored(), "已忽略计数沿用同一套筛选条件");
        assertEquals(1, stats.changes(), "首次建档也计入窗口内变更");

        AssetStore.AssetFilter emptyNodes = filter();
        emptyNodes.staleBefore = now;
        emptyNodes.nodes = List.of();
        assertEquals(0, store.countFiltered(emptyNodes), "受限空节点列表必须恒空");

        AssetStore.AssetFilter emptySelectors = filter();
        emptySelectors.staleBefore = now;
        emptySelectors.labelSelectors = List.of();
        assertEquals(0, store.countFiltered(emptySelectors), "受限空标签列表必须恒空");

        // 标签取值按范围收窄
        assertEquals(List.of("pay"), store.distinctLabelValues("biz", List.of("web-01"), null));
        assertEquals(List.of("pay", "risk"), store.distinctLabelValues("biz", null, null));
        assertEquals(List.of(), store.distinctLabelValues("biz", null, List.of()));
        assertEquals(List.of("pay"), store.distinctLabelValues("biz", null,
                List.of(new AssetStore.LabelSelector("biz", "pay"))));
    }

    @Test
    void labelsWriteRemoveAndRecordHistory() {
        Asset a = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", Map.of());

        Asset updated = store.setLabels(a.id, Map.of("env", "prod", "biz", "pay"), List.of(), "alice", "req-labels");
        assertEquals(Map.of("biz", "pay", "env", "prod"), updated.labels);
        assertEquals("pay", updated.labels.get("biz"));

        List<Map<String, Object>> history = store.history(a.id, 20);
        assertTrue(history.stream().anyMatch(r -> "label:env".equals(r.get("field"))
                && "prod".equals(r.get("new")) && "req-labels".equals(r.get("requestId"))
                && "alice".equals(r.get("actor"))));

        // 冲突：同一键既写又删
        assertThrows(IllegalArgumentException.class,
                () -> store.setLabels(a.id, Map.of("env", "test"), List.of("env"), "alice", "req-2"));

        Asset removed = store.setLabels(a.id, Map.of(), List.of("env"), "alice", "req-3");
        assertFalse(removed.labels.containsKey("env"));
        assertEquals("pay", removed.labels.get("biz"));
        Map<String, Object> removal = store.history(a.id, 20).stream()
                .filter(r -> "label:env".equals(r.get("field")) && "".equals(r.get("new")))
                .findFirst().orElseThrow();
        assertEquals("prod", removal.get("old"));
        assertEquals("req-3", removal.get("requestId"));
    }

    @Test
    void manualAssetLifecycleAndResetFallsBackToDiscovery() {
        Asset a = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        Asset updated = store.updateManual(a.id, "新名称", Map.of("owner", "张工", "ip", "10.0.0.9"),
                List.of(), "alice", "req-u1");
        assertEquals("新名称", updated.name);
        assertEquals("10.0.0.9", updated.attrs.get("ip"), "人工值优先作为生效值");
        assertEquals("张工", updated.owner());
        assertTrue(updated.hasDiscovery());
        assertEquals(1, updated.conflictCount());
        assertEquals(List.of("ip"), updated.conflictKeys());

        // 先恢复采集值，再写入同一字段时最终留下本次人工值
        Asset reset = store.updateManual(a.id, "", Map.of(), List.of("ip"), "alice", "req-u2");
        assertEquals("10.0.0.1", reset.attrs.get("ip"));
        assertEquals(0, reset.conflictCount());
        assertEquals("张工", reset.owner());

        AssetStore.AssetFilter byKeyword = filter();
        byKeyword.keyword = "10.0.0.1";
        assertEquals(1, store.countFiltered(byKeyword), "关键词匹配属性值");

        // 纯人工建档资产：无采集值，状态归档
        Asset manual = store.createManual(AssetStore.TYPE_HOST, "manual-01", "机房设备", "web-01",
                Map.of("owner", "alice"), "tester", "req-c1");
        assertFalse(manual.hasDiscovery());
        assertEquals("archived", manual.status(System.currentTimeMillis()));
        assertThrows(IllegalArgumentException.class,
                () -> store.createManual("unknown-type", "x", "x", "web-01",
                        Map.of(), "tester", "req-c2"),
                "未注册类型拒绝建档");
    }

    @Test
    void purgeOnlyAllowsManualAssetAndClearsBaseline() {
        new InspectStore(jdbc);
        Asset manual = store.createManual(AssetStore.TYPE_HOST, "manual-01", "机房设备", "web-01",
                Map.of("owner", "alice"), "tester", "req-1");
        Asset discovered = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        jdbc.update("INSERT INTO inspect_baselines(type_key, asset_id, asset_key, snapshot_id, set_by, set_at) "
                + "VALUES('host',?,?,?,?,?)", manual.id, "manual-01", 1L, "tester", 1L);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> store.purge(discovered.id));
        assertTrue(ex.getMessage().contains("采集"));

        assertTrue(store.purge(manual.id));
        assertNull(store.get(manual.id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inspect_baselines WHERE type_key='host'", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM asset_attrs WHERE asset_id=?", Integer.class, manual.id));
    }

    @Test
    void typeModelsAggregateCoverageWithoutLeakingValuesAndUpdateValidates() {
        Asset a = store.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "os", "linux"));
        store.updateManual(a.id, "", Map.of("ip", "10.0.0.9"), List.of(), "alice", "req-1");
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02", Map.of("ip", "10.0.0.2"));

        List<Map<String, Object>> models = store.typeModels(filter(), null);
        Map<String, Object> host = models.stream().filter(m -> "host".equals(m.get("key"))).findFirst().orElseThrow();
        assertEquals(2, host.get("assets"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> attrs = (List<Map<String, Object>>) host.get("attrs");
        Map<String, Object> ip = attrs.stream().filter(m -> "ip".equals(m.get("key"))).findFirst().orElseThrow();
        assertEquals(2, ip.get("assets"));
        assertEquals(1.0, ((Number) ip.get("coverage")).doubleValue(), 0.001);
        assertEquals(2, ip.get("discovery"));
        assertEquals(1, ip.get("manual"));
        assertFalse(ip.containsKey("value"), "模型统计不得泄露属性值");

        AssetTypeSchema.AttrMeta meta = new AssetTypeSchema.AttrMeta();
        meta.title = "IP 地址";
        meta.kind = "text";
        AssetTypeSchema schema = new AssetTypeSchema();
        schema.runtimeFields = List.of("up");
        schema.focusFields = List.of("ip");
        schema.attrMeta = new LinkedHashMap<>(Map.of("ip", meta));
        store.updateTypeModel("host", schema);

        List<Map<String, Object>> after = store.typeModels(filter(), null);
        Map<String, Object> hostAfter = after.stream().filter(m -> "host".equals(m.get("key"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> schemaView = (Map<String, Object>) hostAfter.get("schema");
        assertEquals(List.of("ip"), schemaView.get("focusFields"));
        assertFalse((Boolean) schemaView.get("runtimeFieldsDefault"));

        // 校验：关注字段与运行态字段冲突、枚举非法、未知类型
        AssetTypeSchema bad = new AssetTypeSchema();
        bad.runtimeFields = List.of("ip");
        bad.focusFields = List.of("ip");
        assertThrows(IllegalArgumentException.class, () -> store.updateTypeModel("host", bad));

        AssetTypeSchema.AttrMeta enumMeta = new AssetTypeSchema.AttrMeta();
        enumMeta.kind = "enum";
        AssetTypeSchema badEnum = new AssetTypeSchema();
        badEnum.attrMeta = new LinkedHashMap<>(Map.of("env", enumMeta));
        assertThrows(IllegalArgumentException.class, () -> store.updateTypeModel("host", badEnum));

        assertThrows(AssetStore.TypeNotFoundException.class, () -> store.updateTypeModel("nope", new AssetTypeSchema()));

        // 人工值按字段字典校验
        AssetTypeSchema.AttrMeta numMeta = new AssetTypeSchema.AttrMeta();
        numMeta.kind = "number";
        AssetTypeSchema numSchema = new AssetTypeSchema();
        numSchema.attrMeta = new LinkedHashMap<>(Map.of("cores", numMeta));
        store.updateTypeModel("host", numSchema);
        assertThrows(IllegalArgumentException.class,
                () -> store.updateManual(a.id, "", Map.of("cores", "abc"), List.of(), "alice", "req-n"));
        Asset ok = store.updateManual(a.id, "", Map.of("cores", "8"), List.of(), "alice", "req-n2");
        assertEquals("8", ok.attrs.get("cores"));
    }
}
