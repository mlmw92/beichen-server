package com.inspur.beichen.host;

import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProxyControllerTest {

    @Test
    void aggregatesProxyMetricsByNode() {
        VmQueryClient vm = mock(VmQueryClient.class);
        when(vm.queryInstant(any(), eq("proxy_conn_active"), any())).thenReturn(List.of(
                new Series(Map.of("node", "edge-1", "mode", "edge"),
                        List.of(new Point(1L, 3))),
                new Series(Map.of("node", "hub-1", "mode", "hub"),
                        List.of(new Point(1L, 1)))));
        when(vm.queryInstant(any(), eq("proxy_forward_total"), any())).thenReturn(List.of(
                new Series(Map.of("node", "edge-1"), List.of(new Point(1L, 10)))));
        when(vm.queryInstant(any(), eq("proxy_reconnect_total"), any())).thenReturn(List.of());
        when(vm.queryInstant(any(), eq("proxy_dropped_total"), any())).thenReturn(List.of());
        when(vm.queryInstant(any(), eq("proxy_buffer_depth"), any())).thenReturn(List.of());
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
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
        for (String name : List.of("edge-1", "hub-1")) {
            ReportPayload p = new ReportPayload();
            p.node = name;
            nodes.register(p);
        }

        Map<String, Object> body = new ProxyController(vm, nodes).status();

        @SuppressWarnings("unchecked")
        List<ProxyController.ProxyItem> items = (List<ProxyController.ProxyItem>) body.get("items");
        assertEquals(2, body.get("total"));
        assertEquals(2, items.size());
        ProxyController.ProxyItem edge = items.stream()
                .filter(i -> "edge-1".equals(i.node)).findFirst().orElseThrow();
        assertEquals("edge", edge.mode);
        assertEquals(3L, edge.connActive);
        assertEquals(10L, edge.forwardTotal);
        @SuppressWarnings("unchecked")
        Map<String, Long> summary = (Map<String, Long>) body.get("summary");
        assertEquals(1L, summary.get("edgeActive"));
        assertEquals(1L, summary.get("hubActive"));
        assertEquals(10L, summary.get("totalForward"));
    }

    @Test
    void backendQueryFailureReturnsEmptyItemsWithError() {
        VmQueryClient vm = mock(VmQueryClient.class);
        when(vm.queryInstant(any(), eq("proxy_conn_active"), any()))
                .thenThrow(new RuntimeException("vm down"));
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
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

        Map<String, Object> body = new ProxyController(vm, nodes).status();

        assertEquals(0, body.get("total"));
        assertTrue(((String) body.get("error")).contains("vm down"));
    }
}
