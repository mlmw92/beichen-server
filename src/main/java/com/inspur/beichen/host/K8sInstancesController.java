package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/**
 * Kubernetes 监控聚合：集群概览 + 工作节点明细 + 异常 Pod 明细。
 *
 * <p>集群与节点来自即时查询；异常 Pod 走 90 秒范围查询并按样本时间取最新，
 * 避免 VictoriaMetrics 即时查询把同一 Pod 的历史状态全部返回（同一 Pod 出现多行、
 * 已恢复的 Pod 永久留在异常列表）。</p>
 */
@RestController
public class K8sInstancesController {

    private static final long POD_DETAIL_WINDOW_MS = 90_000L;
    private static final long POD_DETAIL_STEP_MS = 15_000L;

    public record Cluster(String node, String instance, String name, String version, boolean up, String group,
                          double nodesTotal, double nodesReady,
                          double podsTotal, double podsRunning, double podsPending, double podsFailed,
                          double podsAbnormal,
                          double deploymentsTotal, double deploymentsUnhealthy,
                          double statefulSetsTotal, double statefulSetsUnhealthy,
                          double daemonSetsTotal, double daemonSetsUnhealthy) {
    }

    public record NodeInfo(String cluster, String instance, String nodeName, String role, String ip,
                           boolean ready, double cpuCores, double memBytes) {
    }

    public record PodInfo(String cluster, String instance, String namespace, String pod,
                          String phase, String status) {
    }

    private final VmQueryClient vm;
    private final NodeRegistry nodes;

    public K8sInstancesController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/middleware/k8s/instances")
    @RequirePermission("middleware:read")
    public Map<String, Object> instances(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        boolean restricted = p != null && !p.isGlobal();
        Map<String, ClusterBase> bases = new LinkedHashMap<>();
        Map<String, Map<String, Double>> metrics = new LinkedHashMap<>();

        for (Series s : queryAll("k8s_cluster_up")) {
            String node = label(s, "node");
            String instance = label(s, "instance");
            if (node.isEmpty() || instance.isEmpty() || s.points().isEmpty()) {
                continue;
            }
            String key = node + "|" + instance;
            bases.computeIfAbsent(key, k -> new ClusterBase(node, instance, label(s, "name"),
                    label(s, "version"), label(s, "group"), last(s) > 0));
        }

        // 配置清单补充：已配置但 Agent 离线、up 指标缺失的集群也要列出来（标记离线）
        for (Node n : nodes.listHostNodes()) {
            if (restricted && !p.canAccessGroup(n.group)) {
                continue;
            }
            ReportPayload payload = nodes.lastPayload(n.hostname);
            if (payload == null || payload.k8sInstances == null) {
                continue;
            }
            for (ReportPayload.K8sInstance ki : payload.k8sInstances) {
                if (ki == null || ki.instance == null || ki.instance.isBlank()) {
                    continue;
                }
                String node = ki.node == null || ki.node.isBlank() ? n.hostname : ki.node;
                bases.computeIfAbsent(node + "|" + ki.instance,
                        k -> new ClusterBase(node, ki.instance, nullToEmpty(ki.name), nullToEmpty(ki.version),
                                nullToEmpty(ki.group), false));
            }
        }

        for (String metric : List.of("k8s_nodes_total", "k8s_nodes_ready",
                "k8s_pods_total", "k8s_pods_running", "k8s_pods_pending", "k8s_pods_failed",
                "k8s_deployments_total", "k8s_deployments_unhealthy",
                "k8s_statefulsets_total", "k8s_statefulsets_unhealthy",
                "k8s_daemonsets_total", "k8s_daemonsets_unhealthy")) {
            metrics.put(metric, latestByCluster(metric));
        }
        Map<String, Double> abnormal = latestByCluster("k8s_pods_abnormal");

        List<Cluster> clusters = new ArrayList<>();
        for (Map.Entry<String, ClusterBase> e : bases.entrySet()) {
            if (restricted && !visibleNode(p, e.getValue().node())) {
                continue;
            }
            String key = e.getKey();
            ClusterBase b = e.getValue();
            double pending = value(metrics, "k8s_pods_pending", key);
            double failed = value(metrics, "k8s_pods_failed", key);
            clusters.add(new Cluster(b.node(), b.instance(), b.name(), b.version(), b.up(), b.group(),
                    value(metrics, "k8s_nodes_total", key),
                    value(metrics, "k8s_nodes_ready", key),
                    value(metrics, "k8s_pods_total", key),
                    value(metrics, "k8s_pods_running", key),
                    pending, failed,
                    abnormal.containsKey(key) ? abnormal.get(key) : pending + failed,
                    value(metrics, "k8s_deployments_total", key),
                    value(metrics, "k8s_deployments_unhealthy", key),
                    value(metrics, "k8s_statefulsets_total", key),
                    value(metrics, "k8s_statefulsets_unhealthy", key),
                    value(metrics, "k8s_daemonsets_total", key),
                    value(metrics, "k8s_daemonsets_unhealthy", key)));
        }
        clusters.sort(Comparator.comparing(Cluster::name));

        List<NodeInfo> nodeOut = buildNodes();
        List<PodInfo> podOut = buildPods();

        // 工作节点与 Pod 不带 Agent 节点标签，按「可见集群」的 instance 归属过滤
        if (restricted) {
            Set<String> allowed = new HashSet<>();
            for (Cluster c : clusters) {
                allowed.add(c.instance());
            }
            nodeOut.removeIf(n -> !allowed.contains(n.instance()));
            podOut.removeIf(pod -> !allowed.contains(pod.instance()));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusters", clusters);
        body.put("nodes", nodeOut);
        body.put("pods", podOut);
        return body;
    }

    private List<NodeInfo> buildNodes() {
        Map<String, NodeBase> bases = new LinkedHashMap<>();
        for (Series s : queryAll("k8s_node_ready")) {
            String instance = label(s, "instance");
            String nodeName = label(s, "node_name");
            if (instance.isEmpty() || nodeName.isEmpty() || s.points().isEmpty()) {
                continue;
            }
            bases.computeIfAbsent(instance + "|" + nodeName, k -> new NodeBase(label(s, "name"), instance,
                    nodeName, label(s, "role"), label(s, "internal_ip"), last(s) > 0));
        }
        Map<String, Double> cpu = latestByNode("k8s_node_cpu_usage_cores");
        Map<String, Double> mem = latestByNode("k8s_node_mem_usage_bytes");
        List<NodeInfo> out = new ArrayList<>();
        for (Map.Entry<String, NodeBase> e : bases.entrySet()) {
            NodeBase b = e.getValue();
            out.add(new NodeInfo(b.cluster(), b.instance(), b.nodeName(), b.role(), b.ip(), b.ready(),
                    round2(cpu.getOrDefault(e.getKey(), 0.0)),
                    round2(mem.getOrDefault(e.getKey(), 0.0))));
        }
        out.sort(Comparator.comparing(NodeInfo::nodeName));
        return out;
    }

    private List<PodInfo> buildPods() {
        long now = System.currentTimeMillis();
        List<Series> series;
        try {
            series = vm.queryRange(null, "k8s_pod_phase", Map.of(),
                    now - POD_DETAIL_WINDOW_MS, now, POD_DETAIL_STEP_MS);
        } catch (RuntimeException e) {
            series = List.of();
        }
        Map<String, PodInfo> best = new LinkedHashMap<>();
        Map<String, Long> latestTs = new HashMap<>();
        for (Series s : series) {
            String instance = label(s, "instance");
            String pod = label(s, "pod");
            if (instance.isEmpty() || pod.isEmpty()) {
                continue;
            }
            Point last = latestPoint(s);
            if (last == null || last.value() == 0) {
                continue;
            }
            String key = label(s, "node") + "|" + instance + "|" + label(s, "namespace") + "|" + pod;
            if (latestTs.getOrDefault(key, Long.MIN_VALUE) >= last.timestamp()) {
                continue;
            }
            latestTs.put(key, last.timestamp());
            String status = label(s, "status");
            if (status.isEmpty()) {
                status = label(s, "phase");
            }
            best.put(key, new PodInfo(label(s, "name"), instance, label(s, "namespace"), pod,
                    label(s, "phase"), status));
        }
        List<PodInfo> out = new ArrayList<>(best.values());
        out.sort(Comparator.comparing(PodInfo::pod));
        return out;
    }

    private List<Series> queryAll(String metric) {
        try {
            return vm.queryInstant(null, metric, Map.of());
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private Map<String, Double> latestByCluster(String metric) {
        return latestByLabels(metric, "node", "instance");
    }

    private Map<String, Double> latestByNode(String metric) {
        return latestByLabels(metric, "instance", "node_name");
    }

    private Map<String, Double> latestByLabels(String metric, String... labelKeys) {
        Map<String, Double> out = new HashMap<>();
        for (Series s : queryAll(metric)) {
            StringBuilder key = new StringBuilder();
            for (String k : labelKeys) {
                String v = label(s, k);
                if (v.isEmpty()) {
                    key.setLength(0);
                    break;
                }
                if (key.length() > 0) {
                    key.append('|');
                }
                key.append(v);
            }
            if (key.length() > 0 && !s.points().isEmpty()) {
                out.put(key.toString(), last(s));
            }
        }
        return out;
    }

    private boolean visibleNode(AuthPrincipal p, String node) {
        Node n = nodes.get(node).orElse(null);
        return n != null && p.canAccessGroup(n.group);
    }

    private static double value(Map<String, Map<String, Double>> metrics, String metric, String key) {
        return metrics.getOrDefault(metric, Map.of()).getOrDefault(key, 0.0);
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static String label(Series s, String key) {
        String v = s.labels().get(key);
        return v == null ? "" : v;
    }

    private static double last(Series s) {
        return s.points().get(s.points().size() - 1).value();
    }

    private static Point latestPoint(Series s) {
        Point best = null;
        for (Point p : s.points()) {
            if (best == null || p.timestamp() > best.timestamp()) {
                best = p;
            }
        }
        return best;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private record ClusterBase(String node, String instance, String name, String version, String group, boolean up) {
    }

    private record NodeBase(String cluster, String instance, String nodeName, String role, String ip, boolean ready) {
    }
}
