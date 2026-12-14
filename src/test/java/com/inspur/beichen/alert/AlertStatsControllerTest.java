package com.inspur.beichen.alert;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.node.Node;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 告警统计：活跃/抑制计数、24 小时分布、Top 规则与资源范围。 */
class AlertStatsControllerTest {

    private final AlertQueryControllerTest.FakeEventStore events =
            new AlertQueryControllerTest.FakeEventStore();
    private final NodeRegistry nodes = new NodeRegistry(new MemoryNodeStore());
    private AlertStatsController controller;

    @BeforeEach
    void setUp() {
        register("n1", "prod");
        register("n2", "other");
        controller = new AlertStatsController(events, nodes);
    }

    private void register(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
    }

    private static AlertEvent event(String ruleId, String name, String node, String state,
                                    String severity, long ts, boolean suppressed) {
        return AlertEvent.builder().ruleId(ruleId).ruleName(name).node(node).state(state)
                .severity(severity).startsAt(ts).suppressed(suppressed).build();
    }

    @Test
    void aggregatesActiveAndRecentEvents() {
        long now = System.currentTimeMillis();
        events.active = List.of(
                event("r1", "CPU 高", "n1", "firing", "critical", now - 1000, false),
                event("r2", "磁盘高", "n2", "firing", "warning", now - 2000, true));
        events.recent = List.of(
                event("r1", "CPU 高", "n1", "firing", "critical", now - 1000, false),
                event("r1", "CPU 高", "n1", "resolved", "critical", now - 3000, false),
                event("r2", "磁盘高", "n2", "firing", "warning", now - 2000, true));

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) controller.stats(AuthPrincipal.superAdmin("a")).getBody();
        assertEquals(2, body.get("firing"));
        assertEquals(1, body.get("suppressed"));
        assertEquals(3, body.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Integer> bySeverity = (Map<String, Integer>) body.get("bySeverity");
        assertEquals(1, bySeverity.get("critical"));
        assertEquals(1, bySeverity.get("warning"));
        @SuppressWarnings("unchecked")
        List<?> top = (List<?>) body.get("topRules");
        assertEquals("r1", ((AlertStatsController.RuleStat) top.get(0)).getRuleId());
        assertEquals(2, ((AlertStatsController.RuleStat) top.get(0)).getTotal());
    }

    @Test
    void excludesOldAndTestEventsFromRecentStats() {
        long now = System.currentTimeMillis();
        events.active = List.of();
        events.recent = List.of(
                event("r1", "CPU 高", "n1", "firing", "warning", now - 1000, false),
                event("r2", "旧事件", "n1", "firing", "warning", now - 25 * 3600_000L, false),
                AlertEvent.builder().ruleId("r3").ruleName("测试").node("n1")
                        .state("firing").severity("info").startsAt(now - 1000)
                        .test(true).build());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) controller.stats(AuthPrincipal.superAdmin("a")).getBody();
        assertEquals(1, body.get("total"));
    }

    @Test
    void restrictsToVisibleNodeGroups() {
        long now = System.currentTimeMillis();
        events.active = List.of(
                event("r1", "CPU 高", "n1", "firing", "warning", now - 1000, false),
                event("r2", "磁盘高", "n2", "firing", "warning", now - 1000, false));
        events.recent = new ArrayList<>(events.active);

        AuthPrincipal limited = new AuthPrincipal("ops", "ops", List.of(),
                List.of("alerts:read"), com.inspur.beichen.auth.Scope.restricted(List.of("prod")), 0);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) controller.stats(limited).getBody();
        assertEquals(1, body.get("firing"));
    }

    static class MemoryNodeStore implements NodeStore {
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
    }
}
