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

/**
 * 主机监控接口：节点最新指标聚合、进程/监听/防火墙快照、中间件实例与总览。
 */
@RestController
public class HostController {

    /** 直接取最新值的节点指标。 */
    private static final List<String> SINGLE_METRICS = List.of(
            "cpu_usage", "mem_used_percent", "load1", "load5", "load15",
            "mem_total_bytes", "mem_used_bytes", "process_total", "tcp_retransmit_rate");

    /** 按节点对多序列求和（多网卡/多磁盘）的节点指标。 */
    private static final List<String> SUM_METRICS = List.of(
            "network_recv_rate", "network_sent_rate", "network_drop_rate",
            "disk_read_rate", "disk_write_rate", "disk_read_iops", "disk_write_iops");

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 中间件实例指标组装器：把快照元信息与 VictoriaMetrics 最新指标合并。 */
    private final MiddlewareInstanceAssembler middlewareInstances;

    /** 创建 HostController 实例，接收NodeRegistry、VmQueryClient。 */
    public HostController(NodeRegistry nodes, VmQueryClient vm) {
        this.nodes = nodes;
        this.vm = vm;
        this.middlewareInstances = new MiddlewareInstanceAssembler(nodes, vm);
    }

    /**
     * 聚合各节点最新指标（单值指标直接取值，磁盘使用率按 disk_used/disk_total 计算，
     * 多序列指标求和），并按权限过滤节点。
     */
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

    /** 即时查询指标；查询失败时降级为空列表，避免单个指标拖垮整页。 */
    private List<Series> safeInstant(String metric) {
        try {
            return vm.queryInstant(null, metric, Map.of());
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 按 node 标签对各序列最新值求和。 */
    private static Map<String, Double> sumByNode(List<Series> series) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Series s : series) {
            String node = s.labels() == null ? null : s.labels().get("node");
            if (node == null || node.isBlank() || s.points().isEmpty()) continue;
            out.merge(node, s.points().get(s.points().size() - 1).value(), Double::sum);
        }
        return out;
    }

    /** 保留两位小数。 */
    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 单个节点的最新指标聚合值。 */
    public static class NodeMetric {
        /** CPU 使用率（%）。 */
        public double cpu;
        /** 内存使用率（%）。 */
        public double mem;
        /** 磁盘使用率（%）。 */
        public double disk;
        /** 1 分钟负载。 */
        public double load1;
        /** 5 分钟负载。 */
        public double load5;
        /** 15 分钟负载。 */
        public double load15;
        /** 网络接收速率（字节/秒）。 */
        public double netIn;
        /** 网络发送速率（字节/秒）。 */
        public double netOut;
        /** 磁盘读速率。 */
        public double diskRead;
        /** 磁盘写速率。 */
        public double diskWr;
        /** 磁盘读 IOPS。 */
        public double diskIopsR;
        /** 磁盘写 IOPS。 */
        public double diskIopsW;
        /** 网络丢包率。 */
        public double netDrop;
        /** TCP 重传率。 */
        public double tcpRetrans;
        /** 内存总量（字节）。 */
        public double memTotal;
        /** 内存已用量（字节）。 */
        public double memUsed;
        /** 进程总数。 */
        public double procCount;
    }

    /** 查询节点进程快照。 */
    @GetMapping("/api/v1/processes")
    @RequirePermission("nodes:read")
    public Object processes(@RequestParam(required = false) String hostname,
                            @RequestParam(required = false) String node,
                            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("processes", payload == null || payload.processes == null ? List.of() : payload.processes);
    }

    /** 查询节点监听端口快照。 */
    @GetMapping("/api/v1/query/listeners")
    @RequirePermission("nodes:read")
    public Object listeners(@RequestParam(required = false) String hostname,
                            @RequestParam(required = false) String node,
                            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("listeners", payload == null || payload.listeners == null ? List.of() : payload.listeners);
    }

    /** 查询节点防火墙规则快照。 */
    @GetMapping("/api/v1/query/firewall")
    @RequirePermission("nodes:read")
    public Object firewall(@RequestParam(required = false) String hostname,
                           @RequestParam(required = false) String node,
                           @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String n = first(hostname, node);
        ReportPayload payload = visiblePayload(n, p);
        return Map.of("rules", payload == null || payload.firewallRules == null ? List.of() : payload.firewallRules);
    }

    /** 查询节点防火墙运行状态。 */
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

    /**
     * 按中间件类型查询实例列表：返回快照元信息与时序库最新性能指标合并后的结果。
     * MySQL 额外返回 clusters 集群健康摘要；K8s 实际由 K8sInstancesController 处理。
     */
    @GetMapping("/api/v1/middleware/{type}/instances")
    @RequirePermission("middleware:read")
    public Map<String, Object> middleware(@PathVariable String type,
                                          @RequestParam(required = false) String hostname,
                                          @RequestParam(required = false) String node,
                                          @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!MiddlewareTypes.known(type) || "k8s".equals(type)) {
            body.put("instances", visibleInstances(type, hostname, node, p));
            return body;
        }
        List<Map<String, Object>> list = assembleSnapshots(type, hostname, node, p);
        body.put("instances", list);
        if ("mysql".equals(type)) {
            body.put("clusters", middlewareInstances.mysqlClusters(list));
        }
        return body;
    }

    /** 查询 Docker 容器与 daemon 主机聚合列表（返回 containers 与 hosts，权限过滤规则与实例列表一致）。 */
    @GetMapping("/api/v1/middleware/docker/containers")
    @RequirePermission("middleware:read")
    public Map<String, Object> dockerContainers(@RequestParam(required = false) String hostname,
                                                @RequestParam(required = false) String node,
                                                @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("containers", assembleSnapshots("docker", hostname, node, p));
        body.put("hosts", middlewareInstances.dockerHosts(visibleHostnames(hostname, node, p)));
        return body;
    }

    /** 收集可见快照中的指定类型实例，并调用组装器合并时序指标。 */
    private List<Map<String, Object>> assembleSnapshots(String type, String hostname, String node, AuthPrincipal p) {
        List<MiddlewareInstanceAssembler.HostSnapshot> snapshots = new ArrayList<>();
        if (hostname != null || node != null) {
            Node host = visibleHost(first(hostname, node), p);
            if (host == null) {
                return List.of();
            }
            addSnapshots(snapshots, host, nodes.lastPayload(host.hostname), type);
        } else {
            for (Node host : nodes.listHostNodes()) {
                if (p != null && !p.canAccessNode(host.hostname, host.group)) {
                    continue;
                }
                addSnapshots(snapshots, host, nodes.lastPayload(host.hostname), type);
            }
        }
        return middlewareInstances.assemble(type, snapshots);
    }

    /** 把单台主机的快照中指定类型实例追加到待组装列表。 */
    private void addSnapshots(List<MiddlewareInstanceAssembler.HostSnapshot> out, Node host,
                              ReportPayload payload, String type) {
        for (Object item : instances(payload, type)) {
            if (item == null) {
                continue;
            }
            out.add(new MiddlewareInstanceAssembler.HostSnapshot(host, middlewareInstances.toMap(item)));
        }
    }

    /** 返回当前主体可见的主机名集合（供 Docker daemon 主机聚合过滤范围外节点）。 */
    private Set<String> visibleHostnames(String hostname, String node, AuthPrincipal p) {
        if (hostname != null || node != null) {
            Node host = visibleHost(first(hostname, node), p);
            return host == null ? Set.of() : Set.of(host.hostname);
        }
        Set<String> out = new HashSet<>();
        for (Node host : nodes.listHostNodes()) {
            if (p == null || p.canAccessNode(host.hostname, host.group)) {
                out.add(host.hostname);
            }
        }
        return out;
    }

    /** 按指定主机名解析可见节点：不存在或无分组权限返回 null，不回退全量。 */
    private Node visibleHost(String node, AuthPrincipal p) {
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
        return n;
    }

    /** 仅在没有指定节点时汇总可见主机；空参数、未知节点或无权访问均不能回退到全量查询。 */
    private List<?> visibleInstances(String type, String hostname, String node, AuthPrincipal principal) {
        if (hostname != null || node != null) {
            return instances(visiblePayload(first(hostname, node), principal), type);
        }
        List<Object> result = new ArrayList<>();
        for (Node host : nodes.listHostNodes()) {
            if (principal != null && !principal.canAccessNode(host.hostname, host.group)) {
                continue;
            }
            result.addAll(instances(nodes.lastPayload(host.hostname), type));
        }
        return result;
    }

    /** 统计各中间件类型在可见节点上的实例总数。 */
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

    /** 获取节点最近一次上报报文；节点不存在或无权访问时返回 null。 */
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

    /** 从上报报文按中间件类型取出对应实例列表，未知类型返回空列表。 */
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

    /** null 安全的列表转换。 */
    private static List<?> list(List<?> l) {
        return l == null ? List.of() : l;
    }

    /** 取第一个非空字符串参数（兼容 hostname 与 node 两种参数名）。 */
    private static String first(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
