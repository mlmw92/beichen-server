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

    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 节点注册表。 */
    private final NodeRegistry nodes;

    /** 创建 ProxyController 实例，接收VmQueryClient、NodeRegistry。 */
    public ProxyController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    /** 汇总各代理节点的活跃连接、转发/丢弃/重连计数与缓冲深度，并给出按模式的汇总统计。 */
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

    /** 将某项 proxy_* 指标的最新值合并进已构建的节点代理项；查询失败时忽略。 */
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

    /** 取序列最后一个点的值并截断为 long，缺失返回 0。 */
    private static long latest(Series s) {
        if (s.points() == null || s.points().isEmpty()) return 0;
        return (long) s.points().get(s.points().size() - 1).value();
    }

    /** 单个代理节点的状态项。 */
    public static class ProxyItem {
        /** 节点名。 */
        public String node;
        /** 代理模式（edge/hub）。 */
        public String mode;
        /** 节点是否在线。 */
        public boolean online;
        /** 活跃连接数。 */
        public long connActive;
        /** 累计转发数。 */
        public long forwardTotal;
        /** 累计丢弃数。 */
        public long droppedTotal;
        /** 累计重连数。 */
        public long reconnectTotal;
        /** 缓冲深度。 */
        public long bufferDepth;
    }
}
