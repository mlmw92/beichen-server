package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostControllerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private HostController controller;

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        for (String metric : List.of("cpu_usage", "mem_used_percent", "load1", "load5", "load15",
                "mem_total_bytes", "mem_used_bytes", "process_total", "tcp_retransmit_rate",
                "disk_total", "disk_used", "network_recv_rate", "network_sent_rate",
                "network_drop_rate", "disk_read_rate", "disk_write_rate",
                "disk_read_iops", "disk_write_iops")) {
            when(vm.queryInstant(any(), eq(metric), any())).thenReturn(List.of());
        }
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<com.inspur.beichen.node.Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(com.inspur.beichen.node.Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        register("h1", "g1");
        register("h2", "g2");
        controller = new HostController(nodes, vm);
    }

    @Test
    void latestUsesGoFieldNamesAndAggregatesAcrossSeries() {
        series("cpu_usage", "h1", 12.345);
        series("cpu_usage", "h2", 44);
        series("disk_total", "h1", 100);
        series("disk_total", "h1", 100);
        series("disk_used", "h1", 75);
        series("disk_used", "h1", 75);
        series("network_recv_rate", "h1", 1.2);
        series("network_recv_rate", "h1", 2.3);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = controller.latest(null);
        @SuppressWarnings("unchecked")
        Map<String, HostController.NodeMetric> metrics =
                (Map<String, HostController.NodeMetric>) body.get("metrics");
        HostController.NodeMetric m1 = metrics.get("h1");
        assertNotNull(m1);
        assertEquals(12.35, m1.cpu);
        assertEquals(75.0, m1.disk);
        assertEquals(3.5, m1.netIn);
        assertEquals(0.0, m1.netOut);
        assertEquals(44.0, metrics.get("h2").cpu);
    }

    @Test
    void latestFiltersRestrictedUserByNodeGroup() {
        series("cpu_usage", "h1", 10);
        series("cpu_usage", "h2", 20);
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = controller.latest(p);
        @SuppressWarnings("unchecked")
        Map<String, HostController.NodeMetric> metrics =
                (Map<String, HostController.NodeMetric>) body.get("metrics");

        assertEquals(1, metrics.size());
        assertTrue(metrics.containsKey("h1"));
    }

    private void series(String metric, String node, double value) {
        @SuppressWarnings("unchecked")
        List<Series> existing = (List<Series>) mockList(metric);
        List<Series> next = new java.util.ArrayList<>(existing);
        next.add(new Series(Map.of("node", node), List.of(new Point(1_765_584_000_000L, value))));
        when(vm.queryInstant(any(), eq(metric), any())).thenReturn(next);
    }

    private List<Series> mockList(String metric) {
        // Mockito 的 thenReturn(List.of()) 已覆盖所有指标；这里返回当前桩的返回值。
        return vm.queryInstant(null, metric, Map.of());
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
