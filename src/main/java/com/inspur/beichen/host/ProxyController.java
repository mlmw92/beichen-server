package com.inspur.beichen.host;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/**
 * 代理（Edge / Hub）状态：与英招一致，从时序库的 proxy_* 自监控指标汇总。
 */
@RestController
public class ProxyController {

    private final VmQueryClient vm;
    private final NodeRegistry nodes;

    public ProxyController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/proxy/status")
    @RequirePermission("agent:read")
    public Map<String, Object> status() {
        Map<String, ProxyItem> byNode = new LinkedHashMap<>();
        List<Series> base;
        try {
            base = vm.queryInstant(null, "proxy_conn_active", Map.of());
        } catch (RuntimeException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("items", List.of());
            body.put("total", 0);
            body.put("error", "查询代理状态失败: " + e.getMessage());
            return body;
        }
        for (Series s : base) {
            String node = s.labels() == null ? null : s.labels().get("node");
            if (node == null || node.isBlank()) continue;
            ProxyItem item = new ProxyItem();
            item.node = node;
            item.mode = s.labels().getOrDefault("mode", "edge");
            Node n = nodes.get(node).orElse(null);
            item.online = n == null || !"offline".equals(n.status);
            item.connActive = latest(s);
            byNode.put(node, item);
        }
        merge(byNode, "proxy_forward_total", (i, v) -> i.forwardTotal = v);
        merge(byNode, "proxy_dropped_total", (i, v) -> i.droppedTotal = v);
        merge(byNode, "proxy_reconnect_total", (i, v) -> i.reconnectTotal = v);
        merge(byNode, "proxy_buffer_depth", (i, v) -> i.bufferDepth = v);

        List<ProxyItem> items = new ArrayList<>(byNode.values());
        Map<String, Long> summary = new LinkedHashMap<>();
        long edge = 0, hub = 0, forward = 0, dropped = 0, reconnect = 0;
        for (ProxyItem i : items) {
            if ("hub".equalsIgnoreCase(i.mode)) hub++;
            else edge++;
            forward += i.forwardTotal;
            dropped += i.droppedTotal;
            reconnect += i.reconnectTotal;
        }
        summary.put("edgeActive", edge);
        summary.put("hubActive", hub);
        summary.put("totalForward", forward);
        summary.put("totalDropped", dropped);
        summary.put("totalReconnect", reconnect);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", items.size());
        body.put("summary", summary);
        return body;
    }

    private void merge(Map<String, ProxyItem> byNode, String metric,
                       java.util.function.ObjLongConsumer<ProxyItem> setter) {
        try {
            for (Series s : vm.queryInstant(null, metric, Map.of())) {
                String node = s.labels() == null ? null : s.labels().get("node");
                ProxyItem item = node == null ? null : byNode.get(node);
                if (item != null) setter.accept(item, latest(s));
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static long latest(Series s) {
        if (s.points() == null || s.points().isEmpty()) return 0;
        return (long) s.points().get(s.points().size() - 1).value();
    }

    public static class ProxyItem {
        public String node;
        public String mode;
        public boolean online;
        public long connActive;
        public long forwardTotal;
        public long droppedTotal;
        public long reconnectTotal;
        public long bufferDepth;
    }
}
