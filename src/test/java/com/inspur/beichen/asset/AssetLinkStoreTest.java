package com.inspur.beichen.asset;

import com.inspur.beichen.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 资产关联与拓扑存储层测试：人工认领/抑制/恢复、关系统计与筛选子图、
 * 单资产邻域遍历以及按请求关联 ID 查变更的范围与截断。
 */
class AssetLinkStoreTest {

    private JdbcTemplate jdbc;
    private AssetStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        store = new AssetStore(jdbc);
    }

    private Asset host(String name, String node, Map<String, String> attrs) {
        return store.upsertDiscovered(AssetStore.TYPE_HOST, name, name, node, attrs);
    }

    private Asset instance(String key, String node, Map<String, String> attrs) {
        return store.upsertDiscovered(AssetStore.TYPE_MIDDLEWARE, key, key, node, attrs);
    }

    @Test
    void manualLinkClaimSuppressionAndRestoreLifecycle() {
        Asset host = host("web-01", "web-01", Map.of());
        Asset inst = instance("redis:127.0.0.1:6379", "web-01", Map.of());

        store.linkDiscovered(inst.id, host.id, "runs_on");
        List<AssetStore.Link> links = store.linksOf(inst.id);
        assertEquals(1, links.size());
        assertEquals("discovery", links.get(0).source());
        assertEquals("web-01", links.get(0).toKey());

        // 人工认领同一条边 → 升级为 manual；采集再次上报不降级
        store.linkManual(inst.id, host.id, "runs_on");
        store.linkDiscovered(inst.id, host.id, "runs_on");
        links = store.linksOf(inst.id);
        assertEquals(1, links.size());
        assertEquals("manual", links.get(0).source());

        // 人工删除 = 逻辑删除：边消失并留下抑制记录，采集不得重建
        store.unlinkManual(inst.id, host.id, "runs_on", "alice");
        assertTrue(store.linksOf(inst.id).isEmpty());
        List<AssetStore.SuppressedLink> suppressed = store.suppressedLinksOf(inst.id);
        assertEquals(1, suppressed.size());
        assertEquals("runs_on", suppressed.get(0).kind());
        assertEquals("alice", suppressed.get(0).createdBy());
        assertEquals("web-01", suppressed.get(0).toKey());

        store.linkDiscovered(inst.id, host.id, "runs_on");
        assertTrue(store.linksOf(inst.id).isEmpty(), "被抑制的边不应被采集重建");

        // 取消抑制后采集可重建，且回到 discovery
        store.restoreDiscovered(inst.id, host.id, "runs_on");
        assertTrue(store.suppressedLinksOf(inst.id).isEmpty());
        store.linkDiscovered(inst.id, host.id, "runs_on");
        links = store.linksOf(inst.id);
        assertEquals(1, links.size());
        assertEquals("discovery", links.get(0).source());

        // 自关联与未知关系类型被拒绝
        assertThrows(IllegalArgumentException.class, () -> store.linkManual(host.id, host.id, "runs_on"));
        assertThrows(IllegalArgumentException.class, () -> store.linkManual(inst.id, host.id, "nope"));
    }

    @Test
    void linkOverviewRespectsScopeOnBothEndsAndCountsIsolatedAssets() {
        Asset h1 = host("web-01", "web-01", Map.of("label.biz", "pay"));
        Asset i1 = instance("redis:1", "web-01", Map.of("label.biz", "pay"));
        Asset h2 = host("db-01", "web-02", Map.of("label.biz", "risk"));
        Asset i2 = instance("redis:2", "web-02", Map.of("label.biz", "risk"));
        Asset lonely = host("lonely-01", "web-01", Map.of("label.biz", "pay"));
        Asset pod = store.upsertDiscovered(AssetStore.TYPE_POD, "pod:1", "pod-1", "web-01",
                Map.of("label.biz", "pay"));
        Asset ignored = host("ignored-01", "web-01", Map.of("label.biz", "pay"));
        store.ignore(ignored.id, "下线", "admin");

        store.linkDiscovered(i1.id, h1.id, "runs_on");
        store.linkDiscovered(i2.id, h2.id, "runs_on");
        // 跨范围边：两端不在同一范围内，受限用户不应看到
        store.linkDiscovered(i1.id, h2.id, "depends_on");

        AssetStore.LinkOverview all = store.linkOverview(null, null);
        assertEquals(3, all.totalLinks());
        assertEquals(2, all.groups().size());
        assertEquals(1, all.assetsWithoutLinks(), "无边资产排除短命对象与已忽略资产");

        AssetStore.LinkOverview g1 = store.linkOverview(List.of("web-01"), null);
        assertEquals(1, g1.totalLinks(), "两端都必须在范围内");
        assertEquals(1, g1.assetsWithoutLinks(), "lonely-01 无边；pod 与 ignored 不计入");

        AssetStore.LinkOverview pay = store.linkOverview(null,
                List.of(new AssetStore.LabelSelector("biz", "pay")));
        assertEquals(1, pay.totalLinks());
        assertEquals(1, pay.assetsWithoutLinks());

        AssetStore.LinkOverview empty = store.linkOverview(null, List.of());
        assertEquals(0, empty.totalLinks());
        assertEquals(0, empty.assetsWithoutLinks());
        assertTrue(empty.groups().isEmpty());
    }

    @Test
    void topologyAroundExpandsByDepthWithStableOrderAndTruncation() {
        Asset h1 = host("web-01", "web-01", Map.of());
        Asset i1 = instance("redis:1", "web-01", Map.of());
        Asset i2 = instance("redis:2", "web-01", Map.of());
        Asset h2 = host("db-01", "web-02", Map.of());
        store.linkDiscovered(i1.id, h1.id, "runs_on");
        store.linkDiscovered(i2.id, i1.id, "depends_on");
        store.linkDiscovered(h2.id, i2.id, "depends_on");

        AssetStore.TopologyResult d1 = store.topologyAround(h1.id, 1, 0);
        assertEquals(1, d1.depth());
        assertEquals(2, d1.nodes().size(), "1 跳只包含直接邻居");
        assertTrue(d1.nodes().stream().anyMatch(n -> n.root() && n.depth() == 0));
        assertEquals(1, d1.edges().size());

        AssetStore.TopologyResult d2 = store.topologyAround(h1.id, 2, 0);
        assertEquals(3, d2.nodes().size());
        assertEquals(2, d2.edges().size());
        // 稳定排序：跳数 → 类型 → 自然键
        for (int i = 1; i < d2.nodes().size(); i++) {
            AssetStore.TopologyNode a = d2.nodes().get(i - 1);
            AssetStore.TopologyNode b = d2.nodes().get(i);
            assertTrue(a.depth() < b.depth()
                    || (a.depth() == b.depth() && a.asset().typeKey.compareTo(b.asset().typeKey) <= 0));
        }

        AssetStore.TopologyResult capped = store.topologyAround(h1.id, 3, 2);
        assertTrue(capped.truncated());
        assertTrue(capped.nodes().size() <= 2);
        for (AssetStore.TopologyEdge e : capped.edges()) {
            assertNotNull(capped.nodes().stream()
                    .filter(n -> n.asset().id == e.fromId() || n.asset().id == e.toId())
                    .findFirst().orElse(null), "边两端都必须在节点集合内");
        }
    }

    @Test
    void topologyByFilterMatchesDimensionsAndPreservesDirection() {
        Asset h1 = host("web-01", "web-01", Map.of());
        Asset h2 = host("db-01", "web-02", Map.of());
        Asset i1 = instance("redis:1", "web-01", Map.of());
        Asset i2 = instance("redis:2", "web-01", Map.of());
        store.linkDiscovered(i1.id, h1.id, "runs_on");
        store.linkDiscovered(i2.id, i1.id, "depends_on");
        store.linkManual(h1.id, i2.id, "depends_on");
        store.linkDiscovered(h2.id, i2.id, "depends_on");

        AssetStore.TopologyFilter all = new AssetStore.TopologyFilter();
        AssetStore.TopologyGraph g = store.topologyByFilter(all);
        assertEquals(4, g.total());
        assertEquals(4, g.edges().size());
        assertFalse(g.truncated());
        // 每个节点都必须被某条边用到
        for (AssetStore.TopologyNode n : g.nodes()) {
            assertTrue(g.edges().stream().anyMatch(e ->
                    e.fromId() == n.asset().id || e.toId() == n.asset().id));
        }

        AssetStore.TopologyFilter depends = new AssetStore.TopologyFilter();
        depends.kinds = List.of("depends_on");
        assertEquals(3, store.topologyByFilter(depends).total());

        AssetStore.TopologyFilter manual = new AssetStore.TopologyFilter();
        manual.sources = List.of("manual");
        AssetStore.TopologyGraph mg = store.topologyByFilter(manual);
        assertEquals(1, mg.total());
        assertEquals(h1.id, mg.edges().get(0).fromId(), "依赖边方向必须原样保留");
        assertEquals(i2.id, mg.edges().get(0).toId());

        AssetStore.TopologyFilter hostType = new AssetStore.TopologyFilter();
        hostType.types = List.of(AssetStore.TYPE_HOST);
        assertEquals(3, store.topologyByFilter(hostType).total(), "两端任一命中类型即选中");

        AssetStore.TopologyFilter node = new AssetStore.TopologyFilter();
        node.nodes = List.of("web-01");
        assertEquals(4, store.topologyByFilter(node).total());

        AssetStore.TopologyFilter scoped = new AssetStore.TopologyFilter();
        scoped.scopeNodes = List.of("web-01");
        AssetStore.TopologyGraph sg = store.topologyByFilter(scoped);
        assertEquals(3, sg.total(), "跨节点边整条排除");
        for (AssetStore.TopologyNode n : sg.nodes()) {
            assertEquals("web-01", n.asset().node);
        }

        AssetStore.TopologyFilter emptyScope = new AssetStore.TopologyFilter();
        emptyScope.labelSelectors = List.of();
        assertEquals(0, store.topologyByFilter(emptyScope).total());

        AssetStore.TopologyFilter capped = new AssetStore.TopologyFilter();
        capped.maxEdges = 2;
        AssetStore.TopologyGraph cg = store.topologyByFilter(capped);
        assertEquals(4, cg.total());
        assertEquals(2, cg.edges().size());
        assertTrue(cg.truncated());
    }

    @Test
    void changesByRequestScopesAndTruncates() {
        Asset h1 = host("web-01", "web-01", Map.of());
        Asset h2 = host("db-01", "web-02", Map.of());
        store.setLabels(h1.id, Map.of("biz", "pay"), List.of(), "alice", "req-1");
        store.setLabels(h2.id, Map.of("biz", "risk"), List.of(), "alice", "req-1");

        AssetStore.ChangesByRequestResult all = store.changesByRequest("req-1", null, null, 0);
        assertEquals(2, all.changes().size());
        assertFalse(all.truncated());
        assertEquals("web-01", all.changes().get(0).naturalKey());
        assertEquals("label:biz", all.changes().get(0).field());
        assertEquals("pay", all.changes().get(0).newValue());

        AssetStore.ChangesByRequestResult scoped = store.changesByRequest("req-1", null,
                List.of(new AssetStore.LabelSelector("biz", "pay")), 0);
        assertEquals(1, scoped.changes().size());
        assertEquals("web-01", scoped.changes().get(0).naturalKey());

        AssetStore.ChangesByRequestResult empty = store.changesByRequest("req-1", null, List.of(), 0);
        assertEquals(0, empty.changes().size());

        AssetStore.ChangesByRequestResult otherNode = store.changesByRequest("req-1",
                List.of("web-02"), null, 0);
        assertEquals(1, otherNode.changes().size());
        assertEquals("db-01", otherNode.changes().get(0).naturalKey());

        AssetStore.ChangesByRequestResult truncated = store.changesByRequest("req-1", null, null, 1);
        assertEquals(1, truncated.changes().size());
        assertTrue(truncated.truncated());

        assertThrows(IllegalArgumentException.class, () -> store.changesByRequest("  ", null, null, 0));
    }
}
