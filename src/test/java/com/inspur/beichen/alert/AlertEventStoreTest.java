package com.inspur.beichen.alert;

import com.inspur.beichen.ingest.Metric;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 告警事件存储：写入 monitor_alert 序列，读取时按 (rule, host, instance) 取最新状态。
 */
class AlertEventStoreTest {

    private final FakeWriter writer = new FakeWriter();
    private final FakeVm vm = new FakeVm();
    private final AlertEventStore store = new AlertEventStore(writer, vm);

    private static AlertEvent event(String ruleId, String node, String instance, String state,
                                    long startsAt, long endsAt, double value) {
        return AlertEvent.builder()
                .id("").ruleId(ruleId).ruleName("规则 " + ruleId).node(node).instance(instance)
                .metric("cpu_usage").operator(">").threshold(90).severity("warning")
                .state(state).value(value).startsAt(startsAt).endsAt(endsAt)
                .message("消息").build();
    }

    @Test
    void addWritesMonitorAlertSeries() {
        store.add(event("r1", "n1", "", "firing", 1000, 0, 95.5));

        assertEquals(1, writer.metrics.size());
        Metric m = writer.metrics.get(0);
        assertEquals("system", m.node);
        assertEquals("monitor_alert", m.name);
        assertEquals("r1", m.labels.get("rule"));
        assertEquals("n1", m.labels.get("host"));
        assertEquals("firing", m.labels.get("state"));
        assertEquals("warning", m.labels.get("severity"));
        assertEquals(">", m.labels.get("operator"));
        assertEquals("90", m.labels.get("threshold"));
        assertEquals(1000L, m.timestamp);
        assertEquals(95.5, m.value);
    }

    @Test
    void resolvedEventUsesEndsAtWhenStartsAtMissing() {
        store.add(event("r1", "n1", "", "resolved", 0, 2000, 80));

        assertEquals(2000L, writer.metrics.get(0).timestamp);
    }

    @Test
    void recentKeepsLatestStatePerRuleHostInstance() {
        vm.series = List.of(
                series(Map.of("rule", "r1", "host", "n1", "instance", "", "state", "firing"), 1000, 95),
                series(Map.of("rule", "r1", "host", "n1", "instance", "", "state", "resolved"), 2000, 80),
                series(Map.of("rule", "r2", "host", "n1", "instance", "", "state", "firing"), 1500, 70));

        List<AlertEvent> events = store.recent(10);

        assertEquals(2, events.size());
        assertEquals("r1", events.get(0).ruleId());
        assertEquals("resolved", events.get(0).state());
        assertEquals(2000, events.get(0).endsAt());
        assertEquals("r2", events.get(1).ruleId());
    }

    @Test
    void activeReturnsFiringOnlyAndSkipsTestEvents() {
        vm.series = List.of(
                series(Map.of("rule", "r1", "host", "n1", "instance", "", "state", "firing"), 1000, 95),
                series(Map.of("rule", "r2", "host", "n1", "instance", "", "state", "resolved"), 2000, 80),
                series(Map.of("rule", "r3", "host", "n1", "instance", "", "state", "firing", "test", "true"), 3000, 1));

        List<AlertEvent> events = store.active();

        assertEquals(1, events.size());
        assertEquals("r1", events.get(0).ruleId());
        assertEquals(1000, events.get(0).startsAt());
        assertEquals("", events.get(0).id(), "ID 不落库，由接口层补稳定 ID");
    }

    @Test
    void recentHonorsLimit() {
        vm.series = List.of(
                series(Map.of("rule", "r1", "host", "n1", "instance", "", "state", "firing"), 1000, 95),
                series(Map.of("rule", "r2", "host", "n1", "instance", "", "state", "firing"), 2000, 95));

        assertEquals(1, store.recent(1).size());
    }

    private static Series series(Map<String, String> labels, long ts, double value) {
        return new Series(new LinkedHashMap<>(labels), List.of(new Point(ts, value)));
    }

    static class FakeWriter extends RemoteWriteClient {
        final List<Metric> metrics = new ArrayList<>();

        FakeWriter() {
            super("http://localhost:1", "/api/v1/write", 1);
        }

        @Override
        public void write(List<Metric> metrics) {
            this.metrics.addAll(metrics);
        }
    }

    static class FakeVm extends VmQueryClient {
        List<Series> series = List.of();

        FakeVm() {
            super("http://localhost:1", "/api/v1/query", "/api/v1/query_range", 1);
        }

        @Override
        public List<Series> queryLookback(String node, String metric, Map<String, String> labels,
                                          Duration lookback) {
            return series;
        }
    }
}
