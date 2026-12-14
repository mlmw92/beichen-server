package com.inspur.beichen.inspect;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 周期化巡检接口：配置读写、服务端折算范围、立即执行与失败上报。 */
class InspectScheduleControllerTest {

    private InspectScheduler scheduler;
    private InspectScheduleController controller;
    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("ops");
    private final AuthPrincipal limited;

    InspectScheduleControllerTest() {
        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1");
        limited = new AuthPrincipal("dev", "dev", List.of(), List.of("inspect:run"), scope, 0);
    }

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AssetStore assets = new AssetStore(jdbc);
        InspectStore store = new InspectStore(jdbc);
        ConfigDocumentStore documents = new ConfigDocumentStore(jdbc);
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
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        InspectService service = new InspectService(assets, store, nodes);
        scheduler = new InspectScheduler(service, documents, user -> {
            if (admin.username().equals(user)) {
                return Optional.of(admin);
            }
            if (limited.username().equals(user)) {
                return Optional.of(limited);
            }
            return Optional.empty();
        }, now::get);
        controller = new InspectScheduleController(scheduler);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> response) {
        return (Map<String, Object>) response.getBody();
    }

    @Test
    void statusReturnsDefaultConfig() {
        ResponseEntity<?> response = controller.status();
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> body = body(response);
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) body.get("config");
        assertEquals(Boolean.FALSE, config.get("enabled"));
        assertEquals(24, config.get("intervalHours"));
    }

    @Test
    void saveOverridesClientScopeWithServerDerivedScope() {
        InspectScheduleConfig cfg = new InspectScheduleConfig();
        cfg.enabled = true;
        cfg.intervalHours = 2;
        cfg.scope = ScopeSnapshot.all();

        ResponseEntity<?> response = controller.save(cfg, limited);

        assertEquals(200, response.getStatusCode().value());
        InspectScheduleConfig saved = scheduler.config();
        assertEquals("limited", saved.scope.nodeMode);
        assertEquals(List.of("web-01"), saved.scope.nodes);
        assertEquals("all", saved.scope.assetMode, "未限制业务标签时不收窄该维度");
        assertEquals("dev", saved.lastChangedBy);
    }

    @Test
    void runNowReturnsRunSummaryAndUpdatesLast() {
        InspectScheduleConfig cfg = new InspectScheduleConfig();
        cfg.enabled = true;
        cfg.scope = ScopeSnapshot.all();
        controller.save(cfg, admin);

        ResponseEntity<?> response = controller.run(admin);

        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> run = body(response);
        assertTrue(((Number) run.get("runId")).longValue() > 0);
        assertEquals(1, run.get("assets"));
        assertEquals(Boolean.TRUE, run.get("manual"));
        assertEquals("ops", run.get("actor"));
        assertNotNull(scheduler.status().last());
    }

    @Test
    void runFailureReturnsBadGatewayWithReason() {
        InspectScheduleConfig cfg = new InspectScheduleConfig();
        cfg.enabled = true;
        cfg.scope = ScopeSnapshot.all();
        controller.save(cfg, admin);

        InspectScheduler blind = new InspectScheduler(
                new InspectService(new AssetStore(TestDb.newJdbc()), new InspectStore(TestDb.newJdbc()),
                        new NodeRegistry(new NodeStore() {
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
                        })),
                new ConfigDocumentStore(TestDb.newJdbc()), user -> Optional.empty(), now::get);
        ResponseEntity<?> response = new InspectScheduleController(blind).run(admin);

        assertEquals(502, response.getStatusCode().value());
        Map<String, Object> body = body(response);
        assertNotNull(body.get("error"));
        assertTrue(body.get("error").toString().contains("范围来源身份"));
    }
}
