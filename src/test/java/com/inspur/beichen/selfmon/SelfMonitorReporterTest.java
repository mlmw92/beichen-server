package com.inspur.beichen.selfmon;

import com.inspur.beichen.ingest.Metric;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 自监控上报器：把当前快照转为 self_* 指标写入时序库。 */
class SelfMonitorReporterTest {

    @Test
    void reportWritesSnapshotMetricsWithClock() {
        SelfMonitor monitor = new SelfMonitor("v", "host-1", () -> 1_700_000_000_000L);
        List<List<Metric>> written = new ArrayList<>();
        SelfMonitorReporter reporter = new SelfMonitorReporter(monitor, written::add,
                () -> 1_700_000_060_000L);

        reporter.report();

        assertEquals(1, written.size());
        List<Metric> metrics = written.get(0);
        assertTrue(metrics.stream().anyMatch(m -> "self_uptime_seconds".equals(m.name)));
        assertTrue(metrics.stream().allMatch(m -> m.timestamp == 1_700_000_060_000L));
        assertTrue(metrics.stream().allMatch(m -> "host-1".equals(m.node)));
    }

    @Test
    void reportPropagatesWriterFailureToCaller() {
        SelfMonitor monitor = new SelfMonitor("v", "host-1", () -> 1_000L);
        SelfMonitorReporter reporter = new SelfMonitorReporter(monitor, metrics -> {
            throw new RuntimeException("tsdb down");
        }, () -> 2_000L);

        RuntimeException e = assertThrows(RuntimeException.class, reporter::report);
        assertEquals("tsdb down", e.getMessage());
    }
}
