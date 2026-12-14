package com.inspur.beichen.inspect;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 配置巡检接口：触发、记录、差异项、标杆与快照。 */
class InspectControllerTest {

    private AssetStore assets;
    private InspectStore store;
    private InspectController controller;
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("ops");

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = TestDb.newJdbc();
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
        controller = new InspectController(new InspectService(assets, store, nodes), store, assets);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> response) {
        return (Map<String, Object>) response.getBody();
    }

    @Test
    void createRunReturnsCreatedRecord() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));

        ResponseEntity<?> response = controller.create(
                new InspectController.RunRequest(null, null, null, null), admin);

        assertEquals(201, response.getStatusCode().value());
        Map<String, Object> run = body(response);
        assertEquals("all", run.get("scope"));
        assertEquals(1, run.get("assets"));
        assertEquals(1, run.get("baselined"));
        assertEquals(0, run.get("findings"));
    }

    @Test
    void listRunsAndFindings() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        controller.create(new InspectController.RunRequest(null, null, null, null), admin);
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.2"));
        Map<String, Object> created = body(controller.create(
                new InspectController.RunRequest(null, null, null, null), admin));
        long id = ((Number) created.get("id")).longValue();

        Map<String, Object> runs = body(controller.runs(0, admin));
        assertEquals(2, ((List<?>) runs.get("runs")).size());

        Map<String, Object> findings = body(controller.findings(id, 0, admin));
        assertEquals(1, ((List<?>) findings.get("findings")).size());
    }

    @Test
    void findingsRejectInvalidIdAndUnknownRun() {
        assertEquals(400, controller.findings(0, 0, admin).getStatusCode().value());
        assertEquals(404, controller.findings(999, 0, admin).getStatusCode().value());
    }

    @Test
    void baselineSetListAndClear() {
        Asset host = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));

        ResponseEntity<?> set = controller.setBaseline(host.id, admin);
        assertEquals(200, set.getStatusCode().value());
        assertEquals("host", body(set).get("typeKey"));

        Map<String, Object> baselines = body(controller.baselines(admin));
        assertEquals(1, ((List<?>) baselines.get("baselines")).size());

        ResponseEntity<?> clear = controller.clearBaseline(host.id, admin);
        assertEquals(200, clear.getStatusCode().value());
        assertEquals(Boolean.TRUE, body(clear).get("cleared"));
        assertTrue(((List<?>) body(controller.baselines(admin)).get("baselines")).isEmpty());

        assertEquals(200, controller.clearBaseline(host.id, admin).getStatusCode().value(),
                "清除不存在的标杆是幂等成功");
    }

    @Test
    void snapshotsAreListedForVisibleAsset() {
        Asset host = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        controller.create(new InspectController.RunRequest(null, null, null, null), admin);
        controller.setBaseline(host.id, admin);

        Map<String, Object> body = body(controller.snapshots(host.id, 0, admin));
        assertEquals(2, ((List<?>) body.get("snapshots")).size(), "巡检与标杆各留一份快照");
    }

    @Test
    void unknownAssetReturns404() {
        assertEquals(404, controller.setBaseline(999, admin).getStatusCode().value());
        assertEquals(404, controller.snapshots(999, 0, admin).getStatusCode().value());
    }
}
