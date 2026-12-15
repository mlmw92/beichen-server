package com.inspur.beichen.container;

import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Kubernetes 管理面：
 * <ul>
 *   <li>{@code /api/v1/container/k8s/clusters}：Agent 上报的集群清单 + 时序库在线状态；</li>
 *   <li>{@code /api/v1/container/k8s/live-configs} 与 {@code live/{cluster}/{cap}}：Server 直连 apiserver 的只读查询；</li>
 *   <li>{@code live/{cluster}/restart|scale|pod}：写操作（{@code container:write}，接审批门禁与审计）。</li>
 * </ul>
 */
@RestController
public class K8sController {

    /** 集群标识白名单正则。 */
    private static final Pattern CLUSTER_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9@._-]{0,63}$");
    /** Kubernetes 命名空间正则（RFC 1123）。 */
    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    /** Kubernetes 对象名正则。 */
    private static final Pattern OBJECT_NAME_PATTERN = Pattern.compile("^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$");
    /** 允许查询的资源类型白名单。 */
    private static final Pattern RESOURCE_PATTERN =
            Pattern.compile("^(pods|deployments|statefulsets|daemonsets|jobs|services|configmaps)$");
    /** 允许写操作的工作负载类型白名单。 */
    private static final Pattern WORKLOAD_KIND_PATTERN = Pattern.compile("^(Deployment|StatefulSet|DaemonSet)$");
    /** 直连只读能力白名单。 */
    private static final Set<String> LIVE_CAPS = Set.of("workloads", "pods", "events", "object", "logs");

    /** 日志默认行数。 */
    private static final int DEFAULT_TAIL_LINES = 200;
    /** 日志最大行数。 */
    private static final int MAX_TAIL_LINES = 500;
    /** 日志时间窗上限（秒）。 */
    private static final int MAX_SINCE_SECONDS = 86400;
    /** 副本数上限。 */
    private static final int MAX_REPLICAS = 500;

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** K8s 直连服务。 */
    private final K8sService service;
    /** 时序查询客户端。 */
    private final VmQueryClient vm;
    /** 审批门禁。 */
    private final ApprovalGate approvalGate;
    /** 审计存储。 */
    private final AuditStore audit;

    /** 构造器，注入节点注册表、K8s 服务、时序查询客户端、审批门禁与审计存储。 */
    @Autowired
    public K8sController(NodeRegistry nodes, K8sService service, VmQueryClient vm,
                         ApprovalGate approvalGate, AuditStore audit) {
        this.nodes = nodes;
        this.service = service;
        this.vm = vm;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    /** 创建 K8sController 实例，接收NodeRegistry、K8sService。 */
    public K8sController(NodeRegistry nodes, K8sService service) {
        this(nodes, service, null, null, null);
    }

    // ---- 集群清单（Agent 上报 + 指标在线状态） ----

    /** 返回可见节点上报的 K8s 集群清单，并合并时序库 k8s_cluster_up 在线状态。 */
    @GetMapping("/api/v1/container/k8s/clusters")
    @RequirePermission("container:read")
    public ResponseEntity<?> clusters(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Map<String, Boolean> online = new HashMap<>();
        if (vm != null) {
            try {
                List<Series> series = vm.queryInstant(null, "k8s_cluster_up", Map.of());
                for (Series s : series) {
                    if (s.points() == null || s.points().isEmpty()) {
                        continue;
                    }
                    String node = label(s, "node");
                    String instance = label(s, "instance");
                    Point last = s.points().get(s.points().size() - 1);
                    online.put(node + "|" + instance, last.value() > 0);
                }
            } catch (RuntimeException ignored) {
                // 时序库不可用时按全部离线处理，而不是让集群清单消失
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        if (nodes != null) {
            for (Node n : nodes.listHostNodes()) {
                ReportPayload payload = nodes.lastPayload(n.hostname);
                if (payload == null || payload.k8sInstances == null) {
                    continue;
                }
                for (ReportPayload.K8sInstance ki : payload.k8sInstances) {
                    if (ki == null || ki.instance == null || ki.instance.isBlank()) {
                        continue;
                    }
                    String node = ki.node == null || ki.node.isBlank() ? n.hostname : ki.node;
                    if (!inScope(principal, node)) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("node", node);
                    row.put("instance", ki.instance);
                    row.put("name", nullToEmpty(ki.name));
                    row.put("version", nullToEmpty(ki.version));
                    row.put("group", nullToEmpty(ki.group));
                    row.put("up", online.getOrDefault(node + "|" + ki.instance, false));
                    out.add(row);
                }
            }
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("node")))
                .thenComparing(m -> String.valueOf(m.get("instance"))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusters", out);
        return ResponseEntity.ok(body);
    }

    /** 判断节点是否在主体数据范围内。 */
    private boolean inScope(AuthPrincipal principal, String node) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        if (nodes == null) {
            return false;
        }
        Node n = nodes.get(node).orElse(null);
        return n != null && principal.canAccessGroup(n.group);
    }

    /** 读取序列标签（缺失返回空串）。 */
    private static String label(Series s, String key) {
        String v = s.labels() == null ? null : s.labels().get(key);
        return v == null ? "" : v;
    }

    /** null 转空串。 */
    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    // ---- 直连只读查询 ----

    /** 返回 k8s-live.yaml 中已配置的集群名列表（脱敏）。 */
    @GetMapping("/api/v1/container/k8s/live-configs")
    @RequirePermission("container:read")
    public ResponseEntity<?> liveConfigs() {
        List<String> names = new ArrayList<>();
        if (service != null && service.config() != null) {
            for (K8sLiveConfig.View c : service.config().list()) {
                if (c.name() != null && !c.name().isEmpty()) {
                    names.add(c.name());
                }
            }
        }
        java.util.Collections.sort(names);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusters", names);
        return ResponseEntity.ok(body);
    }

    /** 直连 apiserver 的只读查询入口，按 cap 分发并校验参数白名单。 */
    @GetMapping("/api/v1/container/k8s/live/{cluster}/{cap}")
    @RequirePermission("container:read")
    public ResponseEntity<?> live(@PathVariable String cluster,
                                  @PathVariable String cap,
                                  @RequestParam(required = false) String namespace,
                                  @RequestParam(required = false) String name,
                                  @RequestParam(required = false) String resource,
                                  @RequestParam(required = false) String container,
                                  @RequestParam(required = false) String tailLines,
                                  @RequestParam(required = false) String sinceSeconds) {
        if (service == null) {
            return plain(501, "K8s 直连查询未启用（缺少 k8s-live.yaml 配置文件）");
        }
        String cl = trim(cluster);
        String capability = trim(cap);
        if (cl.isEmpty() || !LIVE_CAPS.contains(capability)) {
            return plain(400, "不支持的能力（白名单：workloads/pods/events/object/logs）");
        }
        String ns = trim(namespace);
        String objName = trim(name);
        if (!ns.isEmpty() && !NAMESPACE_PATTERN.matcher(ns).matches()) {
            return plain(400, "命名空间不合法");
        }
        try {
            ContainerQueryResult res;
            switch (capability) {
                case "workloads" -> res = service.queryWorkloads(cl, ns);
                case "pods" -> res = service.queryPods(cl, ns);
                case "events" -> {
                    if (!objName.isEmpty() && !OBJECT_NAME_PATTERN.matcher(objName).matches()) {
                        return plain(400, "对象名不合法");
                    }
                    res = service.queryEvents(cl, ns, objName);
                }
                case "object" -> {
                    String resType = trim(resource);
                    if (!RESOURCE_PATTERN.matcher(resType).matches()) {
                        return plain(400,
                                "资源类型不合法（白名单：pods/deployments/statefulsets/daemonsets/jobs/services/configmaps）");
                    }
                    if (ns.isEmpty() || !OBJECT_NAME_PATTERN.matcher(objName).matches()) {
                        return plain(400, "对象详情必须指定合法的 namespace 与 name");
                    }
                    res = service.queryObject(cl, ns, resType, objName);
                }
                default -> {
                    if (ns.isEmpty() || !OBJECT_NAME_PATTERN.matcher(objName).matches()) {
                        return plain(400, "拉取日志必须指定合法的 namespace 与 Pod 名");
                    }
                    String containerName = trim(container);
                    if (!containerName.isEmpty() && !NAMESPACE_PATTERN.matcher(containerName).matches()) {
                        return plain(400, "容器名不合法");
                    }
                    IntParam tail = intParam(tailLines, "tailLines", DEFAULT_TAIL_LINES, 1, MAX_TAIL_LINES);
                    if (tail.error() != null) {
                        return plain(400, tail.error());
                    }
                    IntParam since = intParam(sinceSeconds, "sinceSeconds", 0, 0, MAX_SINCE_SECONDS);
                    if (since.error() != null) {
                        return plain(400, since.error());
                    }
                    res = service.queryLogs(cl, ns, objName, containerName, tail.value(), since.value());
                }
            }
            return ResponseEntity.ok(res.toMap());
        } catch (K8sProxyException e) {
            return upstreamError(cl, e.getMessage());
        }
    }

    /**
     * 整数参数解析结果。
     *
     * @param value 解析值
     * @param error 错误信息（null 表示合法）
     */
    private record IntParam(int value, String error) {
    }

    /** 解析并校验整数查询参数。 */
    private static IntParam intParam(String raw, String key, int def, int min, int max) {
        String v = trim(raw);
        if (v.isEmpty()) {
            return new IntParam(def, null);
        }
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return new IntParam(0, key + " 必须是整数");
        }
        if (n < min || n > max) {
            return new IntParam(0, key + " 超出允许范围（" + min + " ~ " + max + "）");
        }
        return new IntParam(n, null);
    }

    // ---- 写操作 ----

    /** 重启工作负载（滚动重启）。 */
    @PostMapping("/api/v1/container/k8s/live/{cluster}/restart")
    @RequirePermission("container:write")
    public ResponseEntity<?> restart(@PathVariable String cluster,
                                     @RequestParam(required = false) String namespace,
                                     @RequestParam(required = false) String kind,
                                     @RequestParam(required = false) String name,
                                     @RequestParam(required = false) String reason,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal,
                                     HttpServletRequest request) {
        WriteParams p = parseWriteParams(cluster, namespace, kind, name, null, reason, true, false);
        if (p.error != null) {
            return badRequest(p.error);
        }
        String title = "重启工作负载 " + p.kind + "/" + p.name + " @" + p.cluster;
        return writeCommon(request, principal, p, K8sService.KIND_RESTART, title,
                () -> service.restartWorkload(p.cluster, p.namespace, p.kind, p.name));
    }

    /** 调整工作负载副本数。 */
    @PostMapping("/api/v1/container/k8s/live/{cluster}/scale")
    @RequirePermission("container:write")
    public ResponseEntity<?> scale(@PathVariable String cluster,
                                   @RequestParam(required = false) String namespace,
                                   @RequestParam(required = false) String kind,
                                   @RequestParam(required = false) String name,
                                   @RequestParam(required = false) String replicas,
                                   @RequestParam(required = false) String reason,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal,
                                   HttpServletRequest request) {
        WriteParams p = parseWriteParams(cluster, namespace, kind, name, replicas, reason, true, true);
        if (p.error != null) {
            return badRequest(p.error);
        }
        String title = "调整副本数 " + p.kind + "/" + p.name + " → " + p.replicas + " @" + p.cluster;
        return writeCommon(request, principal, p, K8sService.KIND_SCALE, title,
                () -> service.scaleWorkload(p.cluster, p.namespace, p.kind, p.name, p.replicas));
    }

    /** 删除 Pod。 */
    @DeleteMapping("/api/v1/container/k8s/live/{cluster}/pod")
    @RequirePermission("container:write")
    public ResponseEntity<?> deletePod(@PathVariable String cluster,
                                       @RequestParam(required = false) String namespace,
                                       @RequestParam(required = false) String name,
                                       @RequestParam(required = false) String reason,
                                       @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                       AuthPrincipal principal,
                                       HttpServletRequest request) {
        WriteParams p = parseWriteParams(cluster, namespace, null, name, null, reason, false, false);
        if (p.error != null) {
            return badRequest(p.error);
        }
        String title = "删除 Pod " + p.name + " @" + p.cluster;
        return writeCommon(request, principal, p, K8sService.KIND_DELETE, title,
                () -> service.deletePod(p.cluster, p.namespace, p.name));
    }

    /**
     * 写操作参数校验结果。
     *
     * @param cluster  集群名
     * @param namespace 命名空间
     * @param kind     工作负载类型
     * @param name     对象名
     * @param replicas 副本数
     * @param reason   操作原因
     * @param error    错误信息（null 表示合法）
     */
    private record WriteParams(String cluster, String namespace, String kind, String name,
                               int replicas, String reason, String error) {
    }

    /** 校验并归一化写操作参数（集群、命名空间、类型、名称、副本数）。 */
    private static WriteParams parseWriteParams(String cluster, String namespace, String kind, String name,
                                                String replicas, String reason,
                                                boolean needKind, boolean needReplicas) {
        String cl = trim(cluster);
        String ns = trim(namespace);
        String kd = trim(kind);
        String nm = trim(name);
        String rsn = trim(reason);
        if (!CLUSTER_PATTERN.matcher(cl).matches()) {
            return new WriteParams(cl, ns, kd, nm, 0, rsn, "集群标识不合法");
        }
        if (!NAMESPACE_PATTERN.matcher(ns).matches()) {
            return new WriteParams(cl, ns, kd, nm, 0, rsn, "命名空间不合法（写操作必须指定）");
        }
        if (needKind && !WORKLOAD_KIND_PATTERN.matcher(kd).matches()) {
            return new WriteParams(cl, ns, kd, nm, 0, rsn,
                    "工作负载类型不合法（Deployment / StatefulSet / DaemonSet）");
        }
        if (!OBJECT_NAME_PATTERN.matcher(nm).matches()) {
            return new WriteParams(cl, ns, kd, nm, 0, rsn, "名称不合法");
        }
        int n = 0;
        if (needReplicas) {
            try {
                n = Integer.parseInt(trim(replicas));
            } catch (NumberFormatException e) {
                return new WriteParams(cl, ns, kd, nm, 0, rsn,
                        "副本数必须是 0 到 " + MAX_REPLICAS + " 之间的整数");
            }
            if (n < 0 || n > MAX_REPLICAS) {
                return new WriteParams(cl, ns, kd, nm, 0, rsn,
                        "副本数必须是 0 到 " + MAX_REPLICAS + " 之间的整数");
            }
        }
        return new WriteParams(cl, ns, kd, nm, n, rsn, null);
    }

    /** 公共写操作流程：检查直连启用、走审批门禁、执行并记录审计。 */
    private ResponseEntity<?> writeCommon(HttpServletRequest request, AuthPrincipal principal,
                                          WriteParams p, String opsKind, String title,
                                          Supplier<ContainerQueryResult> exec) {
        if (service == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "K8s 直连未启用（缺少 k8s-live.yaml 配置）");
            return ResponseEntity.status(501).body(body);
        }
        if (approvalGate != null) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("cluster", p.cluster);
            params.put("namespace", p.namespace);
            params.put("name", p.name);
            if (!p.kind.isEmpty()) {
                params.put("kind", p.kind);
            }
            if (K8sService.KIND_SCALE.equals(opsKind)) {
                params.put("replicas", String.valueOf(p.replicas));
            }
            ApprovalRequest req = new ApprovalRequest();
            req.params = params;
            req.title = title;
            req.reason = p.reason;
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_OPS_WRITE, opsKind, false, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            ContainerQueryResult res = exec.get();
            recordWrite(request, principal, opsKind, title, null);
            return ResponseEntity.ok(res.toMap());
        } catch (K8sProxyException e) {
            recordWrite(request, principal, opsKind, title, e);
            return upstreamError(p.cluster, e.getMessage());
        }
    }

    /** 记录 K8s 写操作审计（失败不阻断返回）。 */
    private void recordWrite(HttpServletRequest request, AuthPrincipal principal,
                             String action, String detail, K8sProxyException err) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = principal == null || principal.username() == null ? "" : principal.username();
            e.method = request == null ? "" : request.getMethod();
            e.path = request == null ? "" : request.getRequestURI();
            e.status = err == null ? 200 : 502;
            e.remoteIP = ApprovalGate.clientIP(request);
            e.succeeded = err == null;
            e.category = "container";
            e.action = action;
            e.detail = detail;
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断写操作结果
        }
    }

    /** 构造 502 上游 apiserver 错误响应。 */
    private static ResponseEntity<?> upstreamError(String cluster, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("cluster", cluster);
        body.put("live", false);
        return ResponseEntity.status(502).body(body);
    }

    /** 构造 400 JSON 错误响应。 */
    private static ResponseEntity<?> badRequest(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        return ResponseEntity.badRequest().body(body);
    }

    /** 构造纯文本状态响应。 */
    private static ResponseEntity<?> plain(int status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(message);
    }

    /** null 安全去空白。 */
    private static String trim(String v) {
        return v == null ? "" : v.trim();
    }
}
