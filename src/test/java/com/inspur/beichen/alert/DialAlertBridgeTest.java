package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.dial.DialResult;
import com.inspur.beichen.dial.DialTask;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeStore.Heartbeat;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 拨测告警联动：故障/恢复事件、证书阈值去重、任务生命周期与成功对账。 */
class DialAlertBridgeTest {

    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private final List<AlertEvent> added = new ArrayList<>();
    private final List<AlertEvent> active = new ArrayList<>();
    private final List<AlertEvent> notified = new ArrayList<>();
    private AlertEvaluator evaluator;
    private DialAlertBridge bridge;
    private AlertEventStore store;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        new ConfigDocumentPersister(docs, RuleStore.NAMESPACE, null, "yaml")
                .save("[]".getBytes(StandardCharsets.UTF_8), "test");
        StringBuilder seeded = new StringBuilder();
        for (String name : AlertTemplates.seededNames()) {
            seeded.append("- ").append(name).append('\n');
        }
        new ConfigDocumentPersister(docs, RuleStore.SEED_NAMESPACE, null, "yaml")
                .save(seeded.toString().getBytes(StandardCharsets.UTF_8), "test");
        RuleStore rules = new RuleStore(
                new ConfigDocumentPersister(docs, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(docs, RuleStore.SEED_NAMESPACE, null, "yaml"),
                clock::get);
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
        store = new AlertEventStore(
                new RemoteWriteClient("http://localhost:1", "/write", 1),
                new VmQueryClient("http://localhost:1", "/query", "/query_range", 1)) {
            @Override
            public void add(AlertEvent event) {
                added.add(event);
            }

            @Override
            public List<AlertEvent> active() {
                return active;
            }
        };
        evaluator = new AlertEvaluator(rules, nodes,
                new VmQueryClient("http://localhost:1", "/query", "/query_range", 1),
                store, clock::get);
        evaluator.setEventListener(notified::add);
        bridge = new DialAlertBridge(evaluator, clock::get);
    }

    private static DialTask task(String id, String type, String severity, List<String> notify) {
        return new DialTask(id, "官网", type, "example.com", 60, 10, 3, true, false,
                severity, notify, 0, 0);
    }

    @Test
    void failureFiresOnceAndRecoveryResolvesThroughEvaluator() {
        DialTask task = task("dt-1", "http", "critical", List.of("email"));
        DialResult down = new DialResult("dt-1", false, 10.0, 0, 0, 0, "连接拒绝");

        bridge.emitDialAlert(task, down, false);
        bridge.emitDialAlert(task, down, false);

        assertEquals(1, added.size(), "已有活跃故障时不重复触发");
        AlertEvent firing = added.get(0);
        assertTrue(firing.id().startsWith("dial-dt-1-"), firing.id());
        assertEquals("dialtest-dt-1", firing.ruleId());
        assertEquals("拨测 - 官网", firing.ruleName());
        assertEquals("example.com", firing.node());
        assertEquals("dial_test_up", firing.metric());
        assertEquals(0.0, firing.value());
        assertEquals("==", firing.operator());
        assertEquals(1.0, firing.threshold());
        assertEquals("critical", firing.severity());
        assertEquals("firing", firing.state());
        assertEquals("拨测失败：官网 (http example.com) - 连接拒绝", firing.message());
        assertEquals(clock.get(), firing.startsAt());
        assertEquals(List.of("email"), firing.notifyChannels());

        clock.addAndGet(5_000);
        bridge.emitDialAlert(task, DialResult.up("dt-1", 3.0), true);

        assertEquals(2, added.size());
        AlertEvent resolved = added.get(1);
        assertTrue(resolved.id().startsWith("dialr-dt-1-"));
        assertEquals("dialtest-dt-1", resolved.ruleId());
        assertEquals("resolved", resolved.state());
        assertEquals(1.0, resolved.value());
        assertEquals(0, resolved.startsAt());
        assertEquals(clock.get(), resolved.endsAt());
        assertEquals("拨测恢复：官网 (http example.com) 已恢复正常", resolved.message());
        assertEquals(2, notified.size(), "事件均进入统一通知出口");

        bridge.emitDialAlert(task, DialResult.up("dt-1", 3.0), true);
        assertEquals(2, added.size(), "无活跃故障时不发恢复事件");
    }

    @Test
    void defaultSeverityAndEmptyNotifyChannelsOnlyStored() {
        bridge.emitDialAlert(task("dt-2", "http", "", List.of()),
                new DialResult("dt-2", false, 1.0, 0, 0, 0, ""), false);

        AlertEvent ev = added.get(0);
        assertEquals("warning", ev.severity());
        assertEquals("拨测失败：官网 (http example.com)", ev.message());
        assertTrue(ev.notifyChannels() == null || ev.notifyChannels().isEmpty());
        assertEquals(1, notified.size(), "仅平台展示仍进入统一事件出口");
    }

    @Test
    void certWarningRepeatEscalationAndRecovery() {
        DialTask task = task("dt-3", "https", "warning", List.of("email"));
        long notAfter = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli();
        String expiry = LocalDate.ofInstant(Instant.ofEpochMilli(notAfter), ZoneId.systemDefault()).toString();

        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 20.0, notAfter, 200, ""));
        assertEquals(1, added.size());
        AlertEvent first = added.get(0);
        assertTrue(first.id().startsWith("cert-dt-3-"));
        assertEquals("dialcert-dt-3", first.ruleId());
        assertEquals("证书过期 - 官网", first.ruleName());
        assertEquals("dial_test_cert_expiry", first.metric());
        assertEquals("<=", first.operator());
        assertEquals(30.0, first.threshold());
        assertEquals("warning", first.severity());
        assertEquals("firing", first.state());
        assertEquals("SSL 证书即将过期：官网 (https example.com) 剩余 20 天（到期日 " + expiry + "），请尽快更新",
                first.message());

        clock.addAndGet(60_000);
        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 19.0, notAfter, 200, ""));
        assertEquals(1, added.size(), "同级别不重复");
        clock.addAndGet(24L * 3600 * 1000);
        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 18.0, notAfter, 200, ""));
        assertEquals(2, added.size(), "满 24h 重复提醒");

        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 5.0, notAfter, 200, ""));
        assertEquals(3, added.size());
        assertEquals("critical", added.get(2).severity());
        assertEquals(7.0, added.get(2).threshold());
        assertEquals("SSL 证书即将过期：官网 (https example.com) 剩余 5 天（到期日 " + expiry + "），请尽快更新",
                added.get(2).message());

        clock.addAndGet(5_000);
        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 60.0, notAfter, 200, ""));
        assertEquals(4, added.size());
        AlertEvent recovered = added.get(3);
        assertEquals("resolved", recovered.state());
        assertEquals("critical", recovered.severity());
        assertEquals(30.0, recovered.threshold(), "恢复事件阈值取预警阈值");
        assertEquals("SSL 证书恢复正常：官网 (https example.com) 证书有效（到期日 " + expiry + "）",
                recovered.message());
        assertEquals(clock.get(), recovered.endsAt());

        bridge.emitCertAlert(task, new DialResult("dt-3", true, 1, 61.0, notAfter, 200, ""));
        assertEquals(4, added.size(), "恢复后已清理状态，不重复恢复");
    }

    @Test
    void expiredCertMessageAndThreshold() {
        DialTask task = task("dt-4", "https", "warning", List.of());
        long notAfter = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli();
        String expiry = LocalDate.ofInstant(Instant.ofEpochMilli(notAfter), ZoneId.systemDefault()).toString();

        bridge.emitCertAlert(task, new DialResult("dt-4", false, 1, -3.0, notAfter, 200, "SSL 证书已过期"));

        AlertEvent ev = added.get(0);
        assertEquals("critical", ev.severity());
        assertEquals(7.0, ev.threshold());
        assertEquals("SSL 证书已过期：官网 (https example.com) 证书于 " + expiry + " 到期，请立即更新",
                ev.message());
    }

    @Test
    void reconcileTasksResolvesDeletedDisabledAndTargetChanged() {
        DialTask one = task("dt-1", "http", "warning", List.of());
        DialTask two = task("dt-2", "http", "warning", List.of());
        bridge.emitDialAlert(one, DialResult.down("dt-1", 1, "refused"), false);
        bridge.emitDialAlert(two, DialResult.down("dt-2", 1, "refused"), false);
        clock.addAndGet(1_000);

        bridge.reconcileTasks(List.of(new DialTask("dt-1", "官网", "http", "changed.example",
                60, 10, 3, true, false, "warning", List.of(), 0, 0)));

        assertEquals(4, added.size(), "两个旧 firing 均被关闭");
        for (int i = 2; i < 4; i++) {
            AlertEvent e = added.get(i);
            assertEquals("resolved", e.state());
            assertEquals(0, e.startsAt());
            assertEquals(clock.get(), e.endsAt());
            assertEquals("拨测任务已删除、停用或目标已变更，告警状态已关闭", e.message());
        }
        assertEquals(Set.of("dt-1", "dt-2"), Set.copyOf(List.of(
                added.get(2).ruleId().substring("dialtest-".length()),
                added.get(3).ruleId().substring("dialtest-".length()))));

        bridge.emitDialAlert(one, DialResult.up("dt-1", 1), true);
        assertEquals(4, added.size(), "对账清理后不再补发恢复");
    }

    @Test
    void reconcileTasksResolvesDeletedDisabledAndTargetChangedCertAlerts() {
        long notAfter = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli();
        DialTask keep = task("dt-3", "https", "warning", List.of("email"));
        DialTask gone = task("dt-4", "https", "warning", List.of("email"));
        DialTask moved = task("dt-5", "https", "warning", List.of("email"));
        bridge.emitCertAlert(keep, new DialResult("dt-3", true, 1, 5.0, notAfter, 200, ""));
        bridge.emitCertAlert(gone, new DialResult("dt-4", true, 1, 5.0, notAfter, 200, ""));
        bridge.emitCertAlert(moved, new DialResult("dt-5", true, 1, 5.0, notAfter, 200, ""));
        clock.addAndGet(1_000);

        bridge.reconcileTasks(List.of(
                keep,
                new DialTask("dt-5", "官网", "https", "changed.example",
                        60, 10, 3, true, false, "warning", List.of("email"), 0, 0)));

        assertEquals(5, added.size(), "删除与目标变更的证书告警都应被关闭");
        for (int i = 3; i < 5; i++) {
            AlertEvent e = added.get(i);
            assertEquals("resolved", e.state());
            assertEquals(0, e.startsAt());
            assertEquals(clock.get(), e.endsAt());
            assertEquals("拨测任务已删除、停用或目标已变更，告警状态已关闭", e.message());
            assertTrue(e.ruleId().startsWith("dialcert-"), e.ruleId());
        }
        assertEquals(Set.of("dt-4", "dt-5"), Set.copyOf(List.of(
                added.get(3).ruleId().substring("dialcert-".length()),
                added.get(4).ruleId().substring("dialcert-".length()))));
    }

    @Test
    void reconcileTasksResolvesRestoredCertAlertOfDeletedTask() {
        long now = clock.get();
        active.add(AlertEvent.builder().ruleId("dialcert-dt-9").ruleName("证书过期 - 官网")
                .node("example.com").metric("dial_test_cert_expiry").operator("<=")
                .threshold(30).severity("warning").state(AlertEvent.STATE_FIRING)
                .value(5).startsAt(now - 60_000).message("SSL 证书即将过期").build());
        DialAlertBridge restarted = new DialAlertBridge(evaluator, clock::get, store);

        restarted.reconcileTasks(List.of());

        assertEquals(1, added.size());
        assertEquals("dialcert-dt-9", added.get(0).ruleId());
        assertEquals("resolved", added.get(0).state());
        assertEquals("拨测任务已删除、停用或目标已变更，告警状态已关闭", added.get(0).message());
    }

    @Test
    void reconcileSuccessResolvesStaleFiringIdempotently() {
        DialTask task = task("dt-5", "http", "warning", List.of());
        bridge.emitDialAlert(task, DialResult.down("dt-5", 1, "refused"), false);
        clock.addAndGet(2_000);

        bridge.reconcileSuccess(task, DialResult.up("dt-5", 1));
        bridge.reconcileSuccess(task, DialResult.up("dt-5", 1));

        assertEquals(2, added.size());
        AlertEvent resolved = added.get(1);
        assertEquals("resolved", resolved.state());
        assertEquals("dialtest-dt-5", resolved.ruleId());
        assertEquals("拨测恢复：官网 (http example.com) 已恢复正常", resolved.message());
        assertEquals(clock.get(), resolved.endsAt());
        assertEquals(0, resolved.startsAt());
    }

    @Test
    void reconcileSuccessWithoutFiringIsNoop() {
        DialTask task = task("dt-6", "http", "warning", List.of());

        bridge.reconcileSuccess(task, DialResult.up("dt-6", 1));

        assertTrue(added.isEmpty());
        assertTrue(notified.isEmpty());
    }

    @Test
    void restoresActiveDialAndCertStateAfterRestart() {
        long now = clock.get();
        active.addAll(List.of(
                AlertEvent.builder().ruleId("dialtest-dt-1").ruleName("拨测 - 官网")
                        .node("example.com").metric("dial_test_up").operator("==")
                        .threshold(1).severity("critical").state(AlertEvent.STATE_FIRING)
                        .value(0).startsAt(now - 60_000).message("拨测失败：官网").build(),
                AlertEvent.builder().ruleId("dialcert-dt-3").ruleName("证书过期 - 官网")
                        .node("example.com").metric("dial_test_cert_expiry").operator("<=")
                        .threshold(30).severity("warning").state(AlertEvent.STATE_FIRING)
                        .value(20).startsAt(now - 60_000).message("SSL 证书即将过期").build()));
        DialAlertBridge restarted = new DialAlertBridge(evaluator, clock::get, store);

        DialTask t1 = task("dt-1", "http", "critical", List.of("email"));
        restarted.emitDialAlert(t1, DialResult.down("dt-1", 1, "refused"), false);
        assertTrue(added.isEmpty(), "重启后已有拨测故障不重复触发");
        clock.addAndGet(5_000);
        restarted.emitDialAlert(t1, DialResult.up("dt-1", 3.0), true);
        assertEquals(1, added.size());
        assertEquals(AlertEvent.STATE_RESOLVED, added.get(0).state());
        assertEquals("dialtest-dt-1", added.get(0).ruleId());

        DialTask t3 = task("dt-3", "https", "warning", List.of("email"));
        long notAfter = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli();
        restarted.emitCertAlert(t3, new DialResult("dt-3", true, 1, 20.0, notAfter, 200, ""));
        assertEquals(1, added.size(), "重启后同级别证书预警不重复触发");
        clock.addAndGet(24L * 3600 * 1000);
        restarted.emitCertAlert(t3, new DialResult("dt-3", true, 1, 18.0, notAfter, 200, ""));
        assertEquals(2, added.size(), "满 24h 后重复提醒");
    }
}
