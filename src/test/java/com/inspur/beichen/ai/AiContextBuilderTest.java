package com.inspur.beichen.ai;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.alert.AlertEvent;
import com.inspur.beichen.alert.AlertEventStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.dial.DialResult;
import com.inspur.beichen.dial.DialTask;
import com.inspur.beichen.dial.DialTaskStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** AI 上下文摘要：节点在线、活跃告警、拨测异常与资源范围过滤。 */
class AiContextBuilderTest {

    private NodeRegistry nodes;
    private AlertEventStore events;
    private DialTaskStore dial;
    private AiContextBuilder builder;

    @BeforeEach
    void setUp() {
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        ReportPayload h1 = new ReportPayload();
        h1.node = "h1";
        h1.group = "prod";
        nodes.register(h1);
        ReportPayload h2 = new ReportPayload();
        h2.node = "h2";
        h2.group = "prod";
        nodes.register(h2);
        ReportPayload h3 = new ReportPayload();
        h3.node = "h3";
        h3.group = "other";
        nodes.register(h3);
        // h2 标记离线
        nodes.get("h2").orElseThrow().lastSeen = 1L;
        nodes.offlineStale(0);

        events = mock(AlertEventStore.class);
        when(events.active()).thenReturn(List.of(
                AlertEvent.builder().ruleId("r1").ruleName("MySQL 服务离线").node("h1").instance("10.0.0.1:3306")
                        .severity("critical").state("firing").message("MySQL 服务离线").startsAt(1000).build(),
                AlertEvent.builder().ruleId("r2").ruleName("CPU 高").node("h3").severity("warning")
                        .state("firing").message("CPU 92%").startsAt(2000).build()
        ));

        dial = new DialTaskStore(new ConfigDocumentStore(TestDb.newJdbc()));
        DialTask task = dial.create(new DialTask("", "北疆工惠", "https", "https://example.com", 60, 10, 3,
                true, true, "critical", List.of(), 30, 7));
        dial.recordResult(DialResult.down(task.id(), 5000, "连接超时"));

        builder = new AiContextBuilder(nodes, events, dial);
    }

    @Test
    void summarizesNodesAlertsAndDialFailures() {
        String text = builder.build(AuthPrincipal.superAdmin("admin"));
        assertTrue(text.contains("主机共 3 台"), text);
        assertTrue(text.contains("在线 2"), text);
        assertTrue(text.contains("离线 1"), text);
        assertTrue(text.contains("h2"), text);
        assertTrue(text.contains("活跃告警 2 条"), text);
        assertTrue(text.contains("critical 1"), text);
        assertTrue(text.contains("MySQL 服务离线"), text);
        assertTrue(text.contains("CPU 92%"), text);
        assertTrue(text.contains("拨测任务 1 个"), text);
        assertTrue(text.contains("北疆工惠"), text);
        assertTrue(text.contains("连接超时"), text);
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsReturnsStructuredCountsForCharts() {
        Map<String, Object> s = builder.stats(AuthPrincipal.superAdmin("admin"));
        Map<String, Object> hosts = (Map<String, Object>) s.get("hosts");
        assertEquals(3, hosts.get("total"));
        assertEquals(2, hosts.get("online"));
        assertEquals(1, hosts.get("offline"));
        assertEquals(List.of("h2"), hosts.get("offlineHosts"));

        Map<String, Object> alerts = (Map<String, Object>) s.get("alerts");
        assertEquals(2, alerts.get("total"));
        assertEquals(1, alerts.get("critical"));
        assertEquals(1, alerts.get("warning"));
        assertEquals(0, alerts.get("info"));
        List<Map<String, Object>> top = (List<Map<String, Object>>) alerts.get("top");
        assertEquals(2, top.size());
        assertEquals("MySQL 服务离线", top.get(0).get("ruleName"));
        assertEquals("h1", top.get(0).get("node"));

        Map<String, Object> dial = (Map<String, Object>) s.get("dial");
        assertEquals(1, dial.get("total"));
        assertEquals(1, dial.get("down"));
        assertEquals(List.of("北疆工惠"), dial.get("downNames"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsRespectsPrincipalScope() {
        AuthPrincipal restricted = new AuthPrincipal("u1", "u1", List.of("viewer"), List.of("nodes:read"),
                Scope.restricted(List.of("prod")), 0);
        Map<String, Object> s = builder.stats(restricted);
        Map<String, Object> hosts = (Map<String, Object>) s.get("hosts");
        assertEquals(2, hosts.get("total"));
        assertEquals(1, hosts.get("online"));
        assertEquals(1, hosts.get("offline"));
        Map<String, Object> alerts = (Map<String, Object>) s.get("alerts");
        assertEquals(1, alerts.get("total"));
        assertEquals(1, alerts.get("critical"));
    }

    @Test
    void filtersDataByPrincipalScope() {
        AuthPrincipal restricted = new AuthPrincipal("u1", "u1", List.of("viewer"), List.of("nodes:read"),
                Scope.restricted(List.of("prod")), 0);
        String text = builder.build(restricted);
        assertTrue(text.contains("主机共 2 台"), text);
        assertFalse(text.contains("h3"), "范围外节点不应进入上下文");
        assertTrue(text.contains("活跃告警 1 条"), text);
        assertFalse(text.contains("CPU 92%"), "范围外告警不应进入上下文");
    }
}
