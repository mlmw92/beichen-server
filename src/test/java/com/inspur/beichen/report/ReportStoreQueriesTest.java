package com.inspur.beichen.report;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.inspect.InspectFinding;
import com.inspur.beichen.inspect.InspectRun;
import com.inspur.beichen.inspect.InspectStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 报告所需的资产聚合与按节点可见的巡检查询。 */
class ReportStoreQueriesTest {

    private JdbcTemplate jdbc;
    private AssetStore assets;
    private InspectStore inspect;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        assets = new AssetStore(jdbc);
        inspect = new InspectStore(jdbc);
    }

    private void manualAttr(long assetId, String key, String value) {
        jdbc.update("""
                INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by)
                VALUES(?,?,?,'manual',?, 'tester')
                """, assetId, key, value, System.currentTimeMillis());
    }

    @Test
    void reportStatsMatchesFilterAndScope() {
        Asset a = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "label.biz", "pay"));
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-01",
                Map.of("ip", "10.0.0.2", "label.biz", "other"));
        Asset ignored = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-02",
                Map.of("ip", "10.0.0.3", "label.biz", "pay"));
        assets.ignore(ignored.id, "test", "tester");
        manualAttr(a.id, "owner", "alice");
        manualAttr(a.id, "ip", "10.0.0.9"); // 与采集值冲突

        AssetStore.ReportFilter filter = new AssetStore.ReportFilter(null,
                List.of("web-01"), List.of(new AssetStore.LabelSelector("biz", "pay")), 0);
        AssetStore.ReportStats stats = assets.reportStats(filter, 1);
        assertEquals(1, stats.total());
        assertEquals(0, stats.noOwner());
        assertEquals(1, stats.conflict());
        assertEquals(1, stats.changes());
        assertEquals(0, stats.missing());

        AssetStore.ReportStats missing = assets.reportStats(
                new AssetStore.ReportFilter(null, List.of("web-01"), null, Long.MAX_VALUE), 0);
        assertEquals(2, missing.missing(), "staleBefore 大于 last_seen 时计入失联");

        AssetStore.ReportStats ignoredStats = assets.reportStats(
                new AssetStore.ReportFilter(null, List.of("web-02"), List.of(new AssetStore.LabelSelector("biz", "pay")), 0),
                0);
        assertEquals(0, ignoredStats.total(), "默认筛选不含已忽略资产");
        assertEquals(1, ignoredStats.ignored(), "已忽略单独统计");

        // 受限且空清单 -> 恒空，不能退化成不限
        AssetStore.ReportStats emptyNodes = assets.reportStats(
                new AssetStore.ReportFilter(null, List.of(), null, 0), 0);
        assertEquals(0, emptyNodes.total());
        AssetStore.ReportStats emptyLabels = assets.reportStats(
                new AssetStore.ReportFilter(null, null, List.of(), 0), 0);
        assertEquals(0, emptyLabels.total());
        assertEquals(0, assets.countAssets(new AssetStore.ReportFilter("host", List.of(), null, 0)));
    }

    @Test
    void linkOverviewScopesBothEndsAndCountsWithoutLinks() {
        Asset host1 = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("label.biz", "pay"));
        Asset host2 = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-01",
                Map.of("label.biz", "pay"));
        Asset host3 = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-02",
                Map.of("label.biz", "pay"));
        Asset lone = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-04", "web-04", "web-02",
                Map.of("label.biz", "pay"));
        assets.linkDiscovered(host1.id, host2.id, "runs_on");
        assets.linkDiscovered(host2.id, host3.id, "depends_on");
        assets.linkDiscovered(host1.id, host3.id, "depends_on");

        AssetStore.ReportFilter all = new AssetStore.ReportFilter(null, null, null, 0);
        AssetStore.LinkOverview full = assets.linkOverview(all);
        assertEquals(3, full.totalLinks());
        assertEquals(2, full.groups().size(), "按 fromType/kind/toType/source 分组：runs_on 与 depends_on");
        assertEquals(1, full.assetsWithoutLinks(), "只有 web-04 没有任何关系");

        AssetStore.ReportFilter scope = new AssetStore.ReportFilter(null, List.of("web-01"), null, 0);
        AssetStore.LinkOverview narrow = assets.linkOverview(scope);
        assertEquals(1, narrow.totalLinks(), "只统计两端都在范围内的边");
        assertEquals(1, narrow.groups().size());
        assertEquals("runs_on", narrow.groups().get(0).kind());
        assertEquals(0, narrow.assetsWithoutLinks(), "web-01 与 web-02 通过范围内的边相连");

        AssetStore.ReportFilter none = new AssetStore.ReportFilter(null, List.of(), null, 0);
        AssetStore.LinkOverview empty = assets.linkOverview(none);
        assertEquals(0, empty.totalLinks());
        assertEquals(0, empty.assetsWithoutLinks());
        assertNotNull(lone);
    }

    @Test
    void inspectRunsAndFindingsFilterByVisibleNodes() {
        Asset a1 = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", Map.of());
        Asset a2 = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02", Map.of());

        InspectFinding f1 = new InspectFinding(0, 0, a1.id, AssetStore.TYPE_HOST, "web-01", "web-01",
                "web-01", "ip", "changed", "warning", "a", "b", 1000, 0);
        InspectFinding f2 = new InspectFinding(0, 0, a2.id, AssetStore.TYPE_HOST, "web-02", "web-02",
                "web-02", "os", "missing", "critical", "linux", "", 1000, 0);
        InspectFinding deviationHidden = new InspectFinding(0, 0, a1.id, AssetStore.TYPE_HOST, "web-01", "web-01",
                "web-01", "x", "deviation", "warning", "1", "2", 1000, a2.id);
        InspectFinding deviationVisible = new InspectFinding(0, 0, a1.id, AssetStore.TYPE_HOST, "web-01", "web-01",
                "web-01", "y", "deviation", "warning", "1", "2", 1000, a1.id);
        long runId = inspect.createRun(new InspectRun(0, "all", "schedule", 1000, 2, 1, 4, false),
                List.of(new InspectStore.RunMember(a1.id, "web-01", true, 2),
                        new InspectStore.RunMember(a2.id, "web-02", false, 2)),
                List.of(f1, f2, deviationHidden, deviationVisible));

        List<InspectRun> visible = inspect.runsInNodes(10, List.of("web-01"));
        assertEquals(1, visible.size());
        assertEquals(runId, visible.get(0).id());
        assertEquals(1, visible.get(0).assets(), "只统计可见成员");
        assertEquals(1, visible.get(0).baselined());
        assertEquals(2, visible.get(0).findings(), "范围外基线的偏差项不计入");
        assertEquals("scope:mine", visible.get(0).scope());

        InspectStore.FindingsResult result = inspect.findingsInNodes(runId, 100, List.of("web-01"));
        assertTrue(result.visible());
        assertEquals(2, result.findings().size());
        assertTrue(result.findings().stream().allMatch(f -> "web-01".equals(f.node())));

        InspectStore.FindingsResult none = inspect.findingsInNodes(runId, 100, List.of("db-01"));
        assertFalse(none.visible());
        assertTrue(none.findings().isEmpty());
        assertTrue(inspect.runsInNodes(10, List.of("db-01")).isEmpty());

        assertTrue(inspect.findingsInNodes(runId, 100, null).visible());
        assertEquals(4, inspect.findingsInNodes(runId, 100, null).findings().size());
        assertTrue(inspect.runsInNodes(10, null).get(0).assets() == 2);
    }
}
