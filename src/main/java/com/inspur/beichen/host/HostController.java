package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class HostController {

    private static final List<String> SINGLE_METRICS = List.of(
            "cpu_usage", "mem_used_percent", "load1", "load5", "load15",
            "mem_total_bytes", "mem_used_bytes", "process_total", "tcp_retransmit_rate");

    private static final List<String> SUM_METRICS = List.of(
            "network_recv_rate", "network_sent_rate", "network_drop_rate",
            "disk_read_rate", "disk_write_rate", "disk_read_iops", "disk_write_iops");

    private final NodeRegistry nodes;
    private final VmQueryClient vm;

    public HostController(NodeRegistry nodes, VmQueryClient vm) {
        this.nodes = nodes;
        this.vm = vm;
    }

    @GetMapping("/api/v1/nodes/latest")
    @RequirePermission("nodes:read")
    public Map<String, Object> latest(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Map<String, NodeMetric> out = new LinkedHashMap<>();
        for (String name : SINGLE_METRICS) {
            for (Series s : safeInstant(name)) {
                String node = s.labels() == null ? null : s.labels().get("node");
                if (node == null || node.isBlank() || s.points().isEmpty()) continue;
                double v = s.points().get(s.points().size() - 1).value();
                NodeMetric m = out.computeIfAbsent(node, k -> new NodeMetric());
                switch (name) {
                    case "cpu_usage" -> m.cpu = round2(v);
                    case "mem_used_percent" -> m.mem = round2(v);
                    case "load1" -> m.load1 = round2(v);
                    case "load5" -> m.load5 = round2(v);
                    case "load15" -> m.load15 = round2(v);
                    case "mem_total_bytes" -> m.memTotal = v;
                    case "mem_used_bytes" -> m.memUsed = v;
                    case "process_total" -> m.procCount = v;
                    case "tcp_retransmit_rate" -> m.tcpRetrans = round2(v);
                }
            }
        }

        Map<String, Double> diskTotal = sumByNode(safeInstant("disk_total"));
        Map<String, Double> diskUsed = sumByNode(safeInstant("disk_used"));
        for (Map.Entry<String, Double> e : diskTotal.entrySet()) {
            double total = e.getValue();
            if (total <= 0) continue;
            NodeMetric m = out.computeIfAbsent(e.getKey(), k -> new NodeMetric());
            m.disk = round2(diskUsed.getOrDefault(e.getKey(), 0.0) / total * 100);
        }

        for (String name : SUM_METRICS) {
            for (Series s : safeInstant(name)) {
                String node = s.labels() == null ? null : s.labels().get("node");
                if (node == null || node.isBlank() || s.points().isEmpty()) continue;
                double v = s.points().get(s.points().size() - 1).value();
                NodeMetric m = out.computeIfAbsent(node, k -> new NodeMetric());
                switch (name) {
                    case "network_recv_rate" -> m.netIn += v;
                    case "network_sent_rate" -> m.netOut += v;
                    case "network_drop_rate" -> m.netDrop += v;
                    case "disk_read_rate" -> m.diskRead += v;
                    case "disk_write_rate" -> m.diskWr += v;
                    case "disk_read_iops" -> m.diskIopsR += v;
                    case "disk_write_iops" -> m.diskIopsW += v;
                }
            }
        }

        if (p != null && !p.isGlobal()) {
            for (String node : new ArrayList<>(out.keySet())) {
                Node n = nodes.get(node).orElse(null);
                if (n == null || n.group == null || n.group.isBlank() || !p.canAccessGroup(n.group)) {
                    out.remove(node);
                }
            }
        }
        return Map.of("metrics", out);
    }

    private List<Series> safeInstant(String metric) {
        try {
            return vm.queryInstant(null, metric, Map.of());
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Map<String, Double> sumByNode(List<Series> series) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Series s : series) {
            String node = s.labels() == null ? null : s.labels().get("node");
            if (node == null || node.isBlank() || s.points().isEmpty()) continue;
            out.merge(node, s.points().get(s.points().size() - 1).value(), Double::sum);
        }
        return out;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public static class NodeMetric {
        public double cpu;
        public double mem;
        public double disk;
        public double load1;
        public double load5;
        public double load15;
        public double netIn;
        public double netOut;
        public double diskRead;
        public double diskWr;
        public double diskIopsR;
        public double diskIopsW;
        public double netDrop;
        public double tcpRetrans;
        public double memTotal;
        public double memUsed;
        public double procCount;
    }

    @GetMapping("/api/v1/processes")
    @RequirePermission("nodes:read")
    public Object processes(@RequestParam(required = false) String hostname,
                            @RequestParam(required = false) String node,
                            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("processes", payload == null || payload.processes == null ? List.of() : payload.processes);
    }

    @GetMapping("/api/v1/query/listeners")
    @RequirePermission("nodes:read")
    public Object listeners(@RequestParam(required = false) String hostname,
                            @RequestParam(required = false) String node,
                            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("listeners", payload == null || payload.listeners == null ? List.of() : payload.listeners);
    }

    @GetMapping("/api/v1/query/firewall")
    @RequirePermission("nodes:read")
    public Object firewall(@RequestParam(required = false) String hostname,
                           @RequestParam(required = false) String node,
                           @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("rules", payload == null || payload.firewallRules == null ? List.of() : payload.firewallRules);
    }

    @GetMapping("/api/v1/query/firewall/status")
    @RequirePermission("nodes:read")
    public Object firewallStatus(@RequestParam(required = false) String hostname,
                                 @RequestParam(required = false) String node,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", payload == null ? null : payload.firewallStatus);
        return body;
    }

    @GetMapping("/api/v1/middleware/{type}/instances")
    @RequirePermission("middleware:read")
    public Object middleware(@PathVariable String type,
                             @RequestParam(required = false) String hostname,
                             @RequestParam(required = false) String node,
                             @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("instances", instances(payload, type));
    }

    @GetMapping("/api/v1/middleware/docker/containers")
    @RequirePermission("middleware:read")
    public Object dockerContainers(@RequestParam(required = false) String hostname,
                                   @RequestParam(required = false) String node,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("containers", instances(payload, "docker"));
    }

    @GetMapping("/api/v1/middleware/overview")
    @RequirePermission("middleware:read")
    public Map<String, Object> overview(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Node n : nodes.listHostNodes()) {
            if (p != null && !p.isGlobal() && !p.canAccessGroup(n.group)) {
                continue;
            }
            ReportPayload payload = nodes.lastPayload(n.hostname);
            if (payload == null) continue;
            for (String type : List.of("redis", "mysql", "postgres", "nginx", "kafka", "docker",
                    "rocketmq", "k8s", "mongodb", "fastdfs", "rabbitmq", "elasticsearch",
                    "clickhouse", "nacos", "zookeeper")) {
                int size = instances(payload, type).size();
                if (size > 0) counts.merge(type, size, Integer::sum);
            }
        }
        return Map.of("counts", counts);
    }

    private ReportPayload visiblePayload(String node, AuthPrincipal p) {
        if (node == null || node.isBlank()) {
            return null;
        }
        Node n = nodes.get(node).orElse(null);
        if (n == null) {
            return null;
        }
        if (p != null && !p.isGlobal() && !p.canAccessGroup(n.group)) {
            return null;
        }
        return nodes.lastPayload(node);
    }

    private static List<?> instances(ReportPayload p, String type) {
        if (p == null) return List.of();
        return switch (type) {
            case "redis" -> list(p.redisInstances);
            case "mysql" -> list(p.mysqlInstances);
            case "postgres" -> list(p.postgresInstances);
            case "nginx" -> list(p.nginxInstances);
            case "kafka" -> list(p.kafkaInstances);
            case "docker" -> list(p.dockerInstances);
            case "rocketmq" -> list(p.rocketmqInstances);
            case "k8s" -> list(p.k8sInstances);
            case "mongodb" -> list(p.mongoInstances);
            case "fastdfs" -> list(p.fastdfsInstances);
            case "rabbitmq" -> list(p.rabbitmqInstances);
            case "elasticsearch" -> list(p.elasticsearchInstances);
            case "clickhouse" -> list(p.clickhouseInstances);
            case "nacos" -> list(p.nacosInstances);
            case "zookeeper" -> list(p.zookeeperInstances);
            default -> List.of();
        };
    }

    private static List<?> list(List<?> l) {
        return l == null ? List.of() : l;
    }

    private static String first(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
