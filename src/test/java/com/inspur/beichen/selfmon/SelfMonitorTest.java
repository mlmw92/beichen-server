package com.inspur.beichen.selfmon;

import com.inspur.beichen.ingest.Metric;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 自监控收集器：计数器、拉取式统计与指标转换。 */
class SelfMonitorTest {

    @Test
    void snapshotCollectsCountersAndInjectedStats() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        SelfMonitor monitor = new SelfMonitor("9.9.9", "srv-1", now::get);

        monitor.addHttpRequest(200);
        monitor.addHttpRequest(500);
        monitor.addHttpRequest(403);
        monitor.addWrite(null);
        monitor.addWrite(new RuntimeException("write failed"));
        monitor.addQuery(null);
        monitor.addQuery(null);
        monitor.addQuery(new RuntimeException("query failed"));
        monitor.addNotify("email", null);
        monitor.addNotify("email", new RuntimeException("smtp failed"));
        monitor.addNotify("", null);
        monitor.setWsConnections(() -> 3);
        monitor.setAlertStats(() -> new int[]{7, 2});
        monitor.setNodeStats(() -> new int[]{9, 12});
        monitor.setEvalIntervalSeconds(15);
        monitor.addEval();

        now.addAndGet(5_000);
        SelfMonitor.Snapshot s = monitor.snapshot();

        assertEquals("9.9.9", s.version);
        assertEquals("srv-1", s.node);
        assertEquals(1_700_000_000_000L, s.startedAt);
        assertEquals(5, s.uptimeSeconds);
        assertEquals(now.get(), s.collectedAt);
        assertEquals(3, s.http.requests);
        assertEquals(2, s.http.errors);
        assertEquals(2, s.tsdb.writeTotal);
        assertEquals(1, s.tsdb.writeErrors);
        assertEquals(3, s.tsdb.queryTotal);
        assertEquals(1, s.tsdb.queryErrors);
        assertEquals(2, s.notify.sent);
        assertEquals(1, s.notify.failed);
        assertEquals(1, s.notify.byChannel.get("email").sent);
        assertEquals(1, s.notify.byChannel.get("email").failed);
        assertEquals(1, s.notify.byChannel.get("unknown").sent);
        assertEquals(3, s.wsConnections);
        assertEquals(1, s.alert.evalTotal);
        assertEquals(5, s.alert.evalAgeSeconds);
        assertEquals(15, s.alert.evalIntervalSeconds);
        assertEquals(7, s.alert.firing);
        assertEquals(2, s.alert.suppressed);
        assertEquals(9, s.nodes.online);
        assertEquals(12, s.nodes.total);
        assertTrue(s.goroutines > 0);
        assertTrue(s.heapAllocBytes >= 0);
        assertTrue(s.gcCount >= 0);
    }

    @Test
    void evalAgeIsMinusOneBeforeFirstEvaluation() {
        SelfMonitor monitor = new SelfMonitor("v", "n", () -> 1_000L);

        assertEquals(-1, monitor.snapshot().alert.evalAgeSeconds);
        assertEquals(0, monitor.snapshot().alert.evalTotal);
    }

    @Test
    void metricsUseSelfPrefixKindServerAndChannelLabels() {
        SelfMonitor monitor = new SelfMonitor("v", "node-a", () -> 1_700_000_000_000L);
        monitor.addNotify("email", null);
        monitor.addNotify("email", new RuntimeException("smtp"));
        monitor.addEval();

        List<Metric> metrics = monitor.metrics(1_700_000_000_000L);
        Map<String, Metric> byName = metrics.stream()
                .filter(m -> !m.name.contains("channel"))
                .collect(Collectors.toMap(m -> m.name, Function.identity()));

        assertEquals(19, byName.size());
        for (Metric m : metrics) {
            assertTrue(m.name.startsWith("self_"), m.name);
            assertEquals("node-a", m.node);
            assertEquals("server", m.labels.get("kind"));
            assertEquals(1_700_000_000_000L, m.timestamp);
        }
        assertEquals(1, byName.get("self_alert_eval_total").value);
        assertEquals(1, byName.get("self_notify_sent_total").value);
        assertEquals(1, byName.get("self_notify_failed_total").value);
        assertEquals(0, byName.get("self_ws_connections").value);

        Metric sent = metrics.stream()
                .filter(m -> "self_notify_sent_channel_total".equals(m.name))
                .findFirst().orElseThrow();
        Metric failed = metrics.stream()
                .filter(m -> "self_notify_failed_channel_total".equals(m.name))
                .findFirst().orElseThrow();
        assertEquals("email", sent.labels.get("channel"));
        assertEquals("server", sent.labels.get("kind"));
        assertEquals(1, sent.value);
        assertEquals("email", failed.labels.get("channel"));
        assertEquals(1, failed.value);
    }

    @Test
    void snapshotIsSafeWithoutInjectedSuppliers() {
        SelfMonitor monitor = new SelfMonitor("v", "n", () -> 1_000L);
        SelfMonitor.Snapshot s = monitor.snapshot();

        assertEquals(0, s.wsConnections);
        assertEquals(0, s.alert.firing);
        assertEquals(0, s.nodes.total);
        assertNotNull(s.notify.byChannel);
        assertTrue(s.notify.byChannel.isEmpty());
    }
}
