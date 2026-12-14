package com.inspur.beichen.inspect;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 配置巡检：首次建基线、L2 快照比对、L3 标杆偏差与资源范围。 */
class InspectServiceTest {

    private JdbcTemplate jdbc;
    private AssetStore assets;
    private InspectStore store;
    private InspectService service;
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("ops");

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        assets = new AssetStore(jdbc);
        store = new InspectStore(jdbc);
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                Node n = new Node();
                n.hostname = "web-01";
                n.group = "g1";
                return List.of(n);
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        service = new InspectService(assets, store, nodes);
    }

    private Asset host(Map<String, String> attrs) {
        return assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", attrs);
    }

    @Test
    void firstRunEstablishesBaselineWithoutFindings() {
        host(Map.of("ip", "10.0.0.1", "os", "linux"));

        InspectRun run = service.run(new InspectScope(null, null, null, null), admin, "ops");

        assertEquals(1, run.assets());
        assertEquals(1, run.baselined(), "首次巡检只建立基线，不产出差异");
        assertEquals(0, run.findings());
        assertTrue(store.findings(run.id(), 0).isEmpty());
    }

    @Test
    void secondRunReportsChangedMissingAndAddedFields() {
        host(Map.of("ip", "10.0.0.1", "os", "linux", "cpuCores", "8"));
        service.run(new InspectScope(null, null, null, null), admin, "ops");

        // 配置项从资产上消失：属性被删除（而不是本轮上报没带），才应报「缺失」。
        jdbc.update("""
                DELETE FROM asset_attrs
                WHERE `key`='os' AND asset_id=(SELECT id FROM assets WHERE natural_key='web-01')
                """);
        host(Map.of("ip", "10.0.0.2", "cpuCores", "16", "kernel", "5.15"));
        InspectRun run = service.run(new InspectScope(null, null, null, null), admin, "ops");

        Map<String, InspectFinding> byField = new java.util.LinkedHashMap<>();
        for (InspectFinding f : store.findings(run.id(), 0)) {
            byField.put(f.field(), f);
        }
        assertEquals("changed", byField.get("ip").kind());
        assertEquals("warning", byField.get("ip").level());
        assertEquals("10.0.0.1", byField.get("ip").expected());
        assertEquals("10.0.0.2", byField.get("ip").actual());

        assertEquals("changed", byField.get("cpuCores").kind());
        assertEquals("missing", byField.get("os").kind());
        assertEquals("critical", byField.get("os").level());
        assertEquals("linux", byField.get("os").expected());

        assertEquals("added", byField.get("kernel").kind());
        assertEquals("info", byField.get("kernel").level());
        assertEquals("5.15", byField.get("kernel").actual());
        assertEquals(4, run.findings());
    }

    @Test
    void runtimeFieldsAreExcludedByDefault() {
        host(Map.of("ip", "10.0.0.1", "up", "1", "status", "running"));
        service.run(new InspectScope(null, null, null, null), admin, "ops");

        host(Map.of("ip", "10.0.0.1", "up", "0", "status", "stopped"));
        InspectRun run = service.run(new InspectScope(null, null, null, null), admin, "ops");

        assertEquals(0, run.findings(), "运行态字段不进入差异清单");
    }

    @Test
    void explicitFieldsRestrictComparison() {
        host(Map.of("ip", "10.0.0.1", "os", "linux"));
        service.run(new InspectScope(null, null, null, List.of("ip")), admin, "ops");

        host(Map.of("ip", "10.0.0.2", "os", "windows"));
        InspectRun run = service.run(new InspectScope(null, null, null, List.of("ip")), admin, "ops");

        assertEquals(1, run.findings());
        assertEquals("ip", store.findings(run.id(), 0).get(0).field());
    }

    @Test
    void baselineDeviationIsReportedAndBaselineAssetIsSkipped() {
        Asset a = host(Map.of("ip", "10.0.0.1", "os", "linux"));
        service.run(new InspectScope(null, null, null, null), admin, "ops");
        service.setBaseline(a.id, admin, "ops");

        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-01",
                Map.of("ip", "10.0.0.9", "os", "linux"));
        InspectRun run = service.run(new InspectScope(null, null, null, null), admin, "ops");

        List<InspectFinding> findings = store.findings(run.id(), 0);
        assertTrue(findings.stream().anyMatch(f -> "web-02".equals(f.assetKey())
                && "deviation".equals(f.kind()) && "ip".equals(f.field())
                && "10.0.0.1".equals(f.expected()) && "10.0.0.9".equals(f.actual())));
        assertFalse(findings.stream().anyMatch(f -> "web-01".equals(f.assetKey())
                && "deviation".equals(f.kind())), "标杆资产不与自己比较");
    }

    @Test
    void restrictedPrincipalOnlyInspectsVisibleAssets() {
        host(Map.of("ip", "10.0.0.1"));
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("ip", "10.0.0.2"));

        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1");
        AuthPrincipal limited = new AuthPrincipal("dev", "dev", List.of(),
                List.of("inspect:run"), scope, 0);

        InspectRun run = service.run(new InspectScope(null, null, null, null), limited, "dev");

        assertEquals(1, run.assets(), "范围外资产不参与巡检");
        assertEquals(1, run.baselined());
    }

    @Test
    void scopeLabelDescribesFilters() {
        host(Map.of("ip", "10.0.0.1"));
        InspectRun run = service.run(new InspectScope("host", "web-01", "web", null), admin, "ops");
        assertEquals("type:host node:web-01 q:web", run.scope());
    }
}
