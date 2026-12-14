package com.inspur.beichen.alert;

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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 告警影响面：指标标签匹配资产、合并近期变更并给出关系邻域。 */
class AlertImpactControllerTest {

    private JdbcTemplate jdbc;
    private AssetStore assets;
    private AlertImpactController controller;
    private final AuthPrincipal principal = AuthPrincipal.superAdmin("ops");

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        assets = new AssetStore(jdbc);
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        controller = new AlertImpactController(assets, nodes);
    }

    private void seed() {
        Asset host = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01",
                "web-01", Map.of());
        Asset inst = assets.upsertDiscovered(AssetStore.TYPE_MIDDLEWARE,
                "redis:127.0.0.1:6379", "Redis 主节点", "web-01", Map.of("addr", "127.0.0.1:6379"));
        long now = System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO asset_changes(asset_id, field, old_value, new_value, source, actor, kind, at, request_id)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, host.id, "ip", "10.0.0.1", "10.0.0.2", "manual", "ops", "update", now + 1_000L, "r1");
        jdbc.update("""
                INSERT INTO asset_changes(asset_id, field, old_value, new_value, source, actor, kind, at, request_id)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, inst.id, "config", "maxmemory=1g", "maxmemory=2g", "discovery", "", "config", now + 2_000L, "r2");
        jdbc.update("""
                INSERT INTO asset_links(from_id, to_id, kind, source, created_at)
                VALUES(?,?,?,?,?)
                """, host.id, inst.id, "runs", "discovery", 3_000L);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> response) {
        return (Map<String, Object>) response.getBody();
    }

    @Test
    void matchesHostAndInstanceAndMergesChangesByTime() {
        seed();

        ResponseEntity<?> response = controller.impact("web-01", "127.0.0.1:6379", null, principal);
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> data = body(response);
        assertEquals(2, ((List<?>) data.get("matched")).size());

        List<?> changes = (List<?>) data.get("changes");
        assertEquals(4, changes.size(), "建档记录与手工变更按时间倒序合并");
        Map<?, ?> first = (Map<?, ?>) changes.get(0);
        assertEquals("redis:127.0.0.1:6379", first.get("naturalKey"));
        assertEquals("maxmemory=2g", first.get("new"));

        Map<?, ?> topology = (Map<?, ?>) data.get("topology");
        assertEquals("host|web-01", topology.get("root"));
        assertEquals(2, ((List<?>) topology.get("nodes")).size());
        assertEquals(1, ((List<?>) topology.get("edges")).size());
        assertEquals("", data.get("note"));
    }

    @Test
    void noMatchReturnsActionableNoteInsteadOfError() {
        ResponseEntity<?> response = controller.impact("missing-host", "", null, principal);
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> data = body(response);
        assertTrue(((List<?>) data.get("matched")).isEmpty());
        assertTrue(((List<?>) data.get("changes")).isEmpty());
        assertTrue(String.valueOf(data.get("note")).contains("missing-host"));
        assertFalse(data.containsKey("topology"));
    }

    @Test
    void blankLabelsRejected() {
        assertEquals(400, controller.impact(" ", " ", null, principal).getStatusCode().value());
    }

    @Test
    void depthDefaultsToTwoAndCapsAtThree() {
        seed();
        Map<?, ?> byDefault = (Map<?, ?>) body(controller.impact("web-01", "", "0", principal)).get("topology");
        assertEquals(2, byDefault.get("depth"));

        Map<?, ?> capped = (Map<?, ?>) body(controller.impact("web-01", "", "9", principal)).get("topology");
        assertEquals(3, capped.get("depth"));
    }

    @Test
    void restrictedPrincipalDoesNotSeeAssetsOutsideBusinessLabels() {
        seed();
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                Node node = new Node();
                node.hostname = "web-01";
                node.group = "g1";
                return List.of(node);
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        AlertImpactController scoped = new AlertImpactController(assets, nodes);

        // 主机带 label.biz=pay，实例带 label.biz=risk；受限用户只应看到 pay。
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("label.biz", "pay"));
        assets.upsertDiscovered(AssetStore.TYPE_MIDDLEWARE, "redis:127.0.0.1:6379",
                "Redis 主节点", "web-01", Map.of("label.biz", "risk"));

        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1");
        scope.assetMode = Scope.ASSET_LIMITED;
        scope.assetLabels = List.of(new Scope.AssetScope("biz", "pay"));
        AuthPrincipal limited = new AuthPrincipal("dev", "dev", List.of(),
                List.of("assets:read"), scope, 0);

        Map<String, Object> data = body(scoped.impact("web-01", "127.0.0.1:6379", null, limited));
        List<?> matched = (List<?>) data.get("matched");
        assertEquals(1, matched.size(), "业务标签范围外的实例不应出现在影响面");
        assertEquals(AssetStore.TYPE_HOST, ((Map<?, ?>) matched.get(0)).get("typeKey"));
    }
}
