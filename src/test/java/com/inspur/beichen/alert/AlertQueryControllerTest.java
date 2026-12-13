package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 告警事件查询接口：活跃/最近、节点与实例过滤、资源范围、稳定 ID 与规则类型回填。
 */
class AlertQueryControllerTest {

    private final RuleStoreTest.FakeStore rulesDoc = new RuleStoreTest.FakeStore();
    private final RuleStoreTest.FakeStore seedDoc = new RuleStoreTest.FakeStore();
    private final FakeEventStore events = new FakeEventStore();
    private final NodeRegistry nodes = new NodeRegistry(new MemoryNodeStore());
    private RuleStore rules;
    private AckStore acks;
    private AlertQueryController controller;

    @BeforeEach
    void setUp() {
        new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml")
                .save("[]".getBytes(StandardCharsets.UTF_8), "test");
        new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml")
                .save("- 安全事件\n".getBytes(StandardCharsets.UTF_8), "test");
        rules = new RuleStore(
                new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml"));
        rules.create(AlertRule.builder().id("r1").name("PromQL 规则").type("promql").expr("up == 0")
                .severity("warning").scope("all").enabled(true).build());
        registerNode("n1", "prod");
        registerNode("n2", "other");
        acks = new AckStore(TestDb.newJdbc());
        controller = new AlertQueryController(events, rules, nodes);
        controller.setAcks(acks);
    }

    private void registerNode(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
    }

    private static AlertEvent event(String id, String node, String instance) {
        return AlertEvent.builder().id(id).ruleId("r1").ruleName("PromQL 规则").node(node)
                .instance(instance).metric("up == 0").state("firing").severity("warning")
                .startsAt(1000).build();
    }

    @Test
    void activeUsesActiveStoreAndFillsStableIdAndRuleType() {
        events.active = List.of(event("", "n1", "i1"));
        AuthPrincipal global = AuthPrincipal.superAdmin("admin");

        @SuppressWarnings("unchecked")
        List<AlertEvent> alerts = (List<AlertEvent>) controller.list(null, null, "active", null, null, global).get("alerts");

        assertEquals(1, alerts.size());
        assertEquals("r1|n1|i1", alerts.get(0).id());
        assertEquals("promql", alerts.get(0).ruleType());
    }

    @Test
    void firingAliasAlsoUsesActiveStore() {
        events.active = List.of(event("e-1", "n1", ""));

        controller.list(null, null, "firing", null, null, AuthPrincipal.superAdmin("admin"));

        assertTrue(events.activeCalled);
        assertFalse(events.recentCalled);
    }

    @Test
    void recentUsesDefaultLimitAndFiltersByNodeAndInstance() {
        events.recent = List.of(event("e-1", "n1", "i1"), event("e-2", "n2", "i2"), event("e-3", "n1", "i2"));

        Map<String, Object> body = controller.list(null, "n1", null, "i1", null, AuthPrincipal.superAdmin("admin"));

        assertTrue(events.recentCalled);
        assertEquals(100, events.lastLimit);
        @SuppressWarnings("unchecked")
        List<AlertEvent> alerts = (List<AlertEvent>) body.get("alerts");
        assertEquals(1, alerts.size());
        assertEquals("e-1", alerts.get(0).id());
    }

    @Test
    void restrictedPrincipalOnlySeesNodesInScope() {
        events.active = List.of(event("e-1", "n1", ""), event("e-2", "n2", ""));
        AuthPrincipal restricted = new AuthPrincipal("u", "u", List.of("viewer"), List.of("alerts:read"),
                Scope.restricted(List.of("prod")), 0);

        @SuppressWarnings("unchecked")
        List<AlertEvent> alerts = (List<AlertEvent>) controller.list(null, null, "active", null, null, restricted).get("alerts");

        assertEquals(1, alerts.size());
        assertEquals("n1", alerts.get(0).node());
    }

    @Test
    void activeHidesHandledAlertsAndReopenBringsThemBack() {
        events.active = List.of(event("e-1", "n1", "cpu_usage"), event("e-2", "n1", "mem_usage"));
        AuthPrincipal admin = AuthPrincipal.superAdmin("admin");

        assertEquals(2, alertsOf(controller.list(null, null, "active", null, null, admin)));

        acks.ack("PromQL 规则", "n1", "cpu_usage", 1000, "ops1", "", "");
        assertEquals(1, alertsOf(controller.list(null, null, "active", null, null, admin)),
                "认领后移出待处理列表");

        acks.reopen("PromQL 规则", "n1", "cpu_usage", 1000, "ops1");
        assertEquals(2, alertsOf(controller.list(null, null, "active", null, null, admin)),
                "重新打开后回到待处理列表");
    }

    @SuppressWarnings("unchecked")
    private static int alertsOf(Map<String, Object> body) {
        return ((List<AlertEvent>) body.get("alerts")).size();
    }

    @Test
    void limitParameterOverridesDefault() {
        controller.list(null, null, null, null, 7, AuthPrincipal.superAdmin("admin"));
        assertEquals(7, events.lastLimit);
    }

    static class FakeEventStore extends AlertEventStore {
        List<AlertEvent> active = List.of();
        List<AlertEvent> recent = List.of();
        boolean activeCalled;
        boolean recentCalled;
        int lastLimit;

        FakeEventStore() {
            super(new RemoteWriteClient("http://localhost:1", "/write", 1),
                    new VmQueryClient("http://localhost:1", "/query", "/query_range", 1));
        }

        @Override
        public List<AlertEvent> active() {
            activeCalled = true;
            return active;
        }

        @Override
        public List<AlertEvent> recent(int limit) {
            recentCalled = true;
            lastLimit = limit;
            return recent;
        }
    }

    static class MemoryNodeStore implements NodeStore {
        @Override
        public List<Node> loadAll() {
            return new ArrayList<>();
        }

        @Override
        public void upsert(Node node) {
        }

        @Override
        public void flushHeartbeats(List<Heartbeat> states) {
        }
    }
}
