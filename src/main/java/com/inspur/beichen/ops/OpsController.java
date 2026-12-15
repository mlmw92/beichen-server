package com.inspur.beichen.ops;

import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 运维任务接口：动作目录、任务查询/创建/批量下发/取消/删除，写操作经审批门禁。 */
@RestController
public class OpsController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(OpsController.class);

    /** 运维服务。 */
    private final OpsService ops;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 审批门禁（可空）。 */
    private final ApprovalGate approvalGate;
    /** 审计存储（可空）。 */
    private final AuditStore audit;

    /** 创建 OpsController 实例，接收OpsService、NodeRegistry、ApprovalGate、AuditStore。 */
    @Autowired
    public OpsController(OpsService ops, NodeRegistry nodes, ApprovalGate approvalGate, AuditStore audit) {
        this.ops = ops;
        this.nodes = nodes;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    /** 无审批与审计依赖的简化构造器（测试用）。 */
    public OpsController(OpsService ops, NodeRegistry nodes) {
        this(ops, nodes, null, null);
    }

    /** 返回动作目录、权限点、危险规则，以及可选节点或节点列表的能力声明。 */
    @GetMapping("/api/v1/ops/actions")
    @RequirePermission("ops:read")
    public ResponseEntity<?> actions(@RequestParam(required = false) String node,
                                     @RequestParam(name = "nodes", required = false) String nodesParam,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("actions", ops.actions());
        body.put("permissions", Map.of("read", "ops:read", "exec", "ops:exec"));
        body.put("dangerRules", DangerRules.rules());
        if (node != null && !node.isBlank()) {
            if (!visible(principal, node)) {
                return ResponseEntity.status(404).body(Map.of("error", "节点不存在"));
            }
            List<String> support = ops.store().caps(node);
            body.put("nodeSupport", support);
            body.put("nodeSupportKnown", !support.isEmpty());
        }
        if (nodesParam != null && !nodesParam.isBlank()) {
            Map<String, List<String>> caps = new LinkedHashMap<>();
            int i = 0;
            for (String raw : nodesParam.split(",")) {
                if (i++ >= 200) break;
                String n = raw.trim();
                if (n.isEmpty() || !visible(principal, n)) continue;
                caps.put(n, ops.store().caps(n));
            }
            body.put("nodeCaps", caps);
        }
        return ResponseEntity.ok(body);
    }

    /** 按条件查询任务列表，并按权限过滤不可见任务。 */
    @GetMapping("/api/v1/ops/tasks")
    @RequirePermission("ops:read")
    public ResponseEntity<?> tasks(@RequestParam(defaultValue = "100") int limit,
                                   @RequestParam(required = false) String node,
                                   @RequestParam(required = false) String state,
                                   @RequestParam(required = false) String kind,
                                   @RequestParam(required = false) String batchId,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        if (node != null && !node.isBlank() && !visible(principal, node)) {
            return ResponseEntity.status(404).body(Map.of("error", "节点不存在"));
        }
        List<OpsTask> all = ops.store().list(limit, node, state, kind, batchId);
        List<OpsTask> visible = all.stream().filter(t -> canSee(principal, t)).toList();
        return ResponseEntity.ok(Map.of("tasks", visible.stream().map(this::view).toList()));
    }

    /** 查询单个任务详情。 */
    @GetMapping("/api/v1/ops/tasks/{id}")
    @RequirePermission("ops:read")
    public ResponseEntity<?> task(@PathVariable String id,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        OpsTask t = ops.store().get(id);
        if (t == null || !canSee(principal, t)) {
            return ResponseEntity.status(404).body(Map.of("error", "任务不存在"));
        }
        return ResponseEntity.ok(Map.of("task", view(t)));
    }

    /**
     * 创建单节点任务：校验节点在线与权限、参数与文件引用；写操作在开启审批时转为待审批单（返回 202），
     * 否则直接创建任务并记录审计。
     */
    @PostMapping("/api/v1/ops/tasks")
    @RequirePermission("ops:exec")
    public ResponseEntity<?> create(@RequestBody CreateTaskRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal,
                                    jakarta.servlet.http.HttpServletRequest request) {
        if (req.node() == null || req.node().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少目标节点"));
        }
        if (!visible(principal, req.node())) {
            return ResponseEntity.status(404).body(Map.of("error", "节点不存在"));
        }
        Node nd = nodes.get(req.node()).orElse(null);
        if (nd == null) {
            return ResponseEntity.status(404).body(Map.of("error", "节点不存在"));
        }
        if (!"online".equals(nd.status)) {
            return ResponseEntity.status(409).body(Map.of("error",
                    "节点 " + nd.hostname + " 当前不在线（状态 " + nd.status + "），指令无法下发"));
        }

        OpsService.ValidatedAction checked;
        try {
            checked = ops.validateAction(req.kind(), req.params());
            // 文件引用无效同样属于输入错误：放在门禁前，避免把注定失败的单子推给审批人。
            ops.resolveFile(checked.action(), checked.params());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        OpsAction action = checked.action();

        // 双人复核：写类动作在开启审批后不再直接下发，而是登记成待审批单并返回 202。
        // 位置在参数校验之后、创建任务之前：参数本来就写错的请求不该推给审批人。
        if (!action.readOnly() && approvalGate != null) {
            ApprovalRequest approval = new ApprovalRequest();
            approval.node = nd.hostname;
            approval.params = checked.params();
            approval.reason = req.reason();
            approval.title = action.title() + "（写操作） @ " + nd.hostname;
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_OPS_WRITE, action.kind(), action.readOnly(), approval);
            if (pending != null) {
                return pending;
            }
        }

        try {
            OpsTask t = ops.create(req.node(), action.kind(), checked.params(),
                    principal == null ? "" : principal.username(), request.getRemoteAddr(), req.reason());
            recordCreateAudit(request, principal, t, req.reason());
            return ResponseEntity.status(201).body(Map.of("task", view(t)));
        } catch (OpsService.UnsupportedActionException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 批量创建任务：先筛选可见且在线的节点，参数校验后对写操作走审批门禁，
     * 再逐节点创建；返回批次汇总与逐节点结果。
     */
    @PostMapping("/api/v1/ops/tasks/batch")
    @RequirePermission("ops:exec")
    public ResponseEntity<?> createBatch(@RequestBody CreateBatchRequest req,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal,
                                         jakarta.servlet.http.HttpServletRequest request) {
        if (req.nodes() == null || req.nodes().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "必须指定至少一个目标节点"));
        }
        List<String> eligible = new ArrayList<>();
        List<OpsService.BatchItem> problems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : req.nodes()) {
            if (raw == null) continue;
            String n = raw.trim();
            if (n.isEmpty() || !seen.add(n)) continue;
            if (!visible(principal, n)) {
                problems.add(new OpsService.BatchItem(n, null, null, false, "节点不存在"));
                continue;
            }
            Node nd = nodes.get(n).orElse(null);
            if (nd == null) {
                problems.add(new OpsService.BatchItem(n, null, null, false, "节点不存在"));
                continue;
            }
            if (!"online".equals(nd.status)) {
                problems.add(new OpsService.BatchItem(n, null, null, false,
                        "节点 " + n + " 不在线（状态 " + nd.status + "）：指令只能随上报响应送回"));
                continue;
            }
            eligible.add(n);
        }
        if (eligible.isEmpty()) {
            return ResponseEntity.status(409).body(Map.of(
                    "error", "没有任何节点可以下发（原因见 items）",
                    "batch", Map.of("batchId", "", "kind", req.kind() == null ? "" : req.kind(),
                            "total", problems.size(), "created", 0, "failed", problems.size(),
                            "items", problems)));
        }

        OpsService.ValidatedAction checked;
        try {
            checked = ops.validateAction(req.kind(), req.params());
            ops.resolveFile(checked.action(), checked.params());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        OpsAction action = checked.action();

        // 批量同样要拦：只拦单条、放过批量等于给审批留了一条多节点旁路。
        // 审批单只覆盖通过前置检查的节点（eligible），跳过的数量记在 extra 里。
        if (!action.readOnly() && approvalGate != null) {
            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("nodes", String.valueOf(eligible.size()));
            if (!problems.isEmpty()) {
                extra.put("skipped", String.valueOf(problems.size()));
            }
            ApprovalRequest approval = new ApprovalRequest();
            approval.node = eligible.get(0);
            approval.nodes = new ArrayList<>(eligible);
            approval.params = checked.params();
            approval.reason = req.reason();
            approval.extra = extra;
            approval.title = action.title() + "（写操作） @ " + eligible.size() + " 个节点";
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_OPS_WRITE, action.kind(), action.readOnly(), approval);
            if (pending != null) {
                return pending;
            }
        }

        try {
            OpsService.BatchResult result = ops.createBatch(eligible, action.kind(), checked.params(),
                    principal == null ? "" : principal.username(), request.getRemoteAddr(), req.reason());
            List<OpsService.BatchItem> items = new ArrayList<>(problems);
            items.addAll(result.items());
            int created = result.created();
            int failed = items.size() - created;
            recordBatchAudit(request, principal, result, items.size(), created, failed, req.reason());
            Map<String, Object> batch = new LinkedHashMap<>();
            batch.put("batchId", result.batchId());
            batch.put("kind", result.kind());
            batch.put("total", items.size());
            batch.put("created", created);
            batch.put("failed", failed);
            batch.put("items", items);
            return ResponseEntity.status(created == 0 ? 409 : 201).body(Map.of("batch", batch));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** 按任务 ID 列表或批次 ID 取消排队中的任务。 */
    @PostMapping("/api/v1/ops/tasks/cancel")
    @RequirePermission("ops:exec")
    public ResponseEntity<?> cancel(@RequestBody CancelRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<OpsService.CancelItem> blocked = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        if (req.batchId() != null && !req.batchId().isBlank()) {
            for (OpsTask t : ops.store().list(200, null, null, null, req.batchId())) {
                if (canSee(principal, t)) {
                    ids.add(t.id);
                } else {
                    blocked.add(new OpsService.CancelItem(t.id, t.node, false, null, "任务不存在"));
                }
            }
            if (ids.isEmpty() && blocked.isEmpty()) {
                return ResponseEntity.status(404).body(Map.of("error", "批次不存在或该批没有任何任务"));
            }
        } else {
            for (String id : req.ids() == null ? List.<String>of() : req.ids()) {
                if (id == null || id.isBlank()) continue;
                OpsTask t = ops.store().get(id.trim());
                if (t == null || !canSee(principal, t)) {
                    blocked.add(new OpsService.CancelItem(id.trim(), null, false, null, "任务不存在"));
                } else {
                    ids.add(t.id);
                }
            }
            if (ids.isEmpty() && blocked.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "请提供 ids 或 batchId"));
            }
        }
        OpsService.CancelResult res = ops.cancel(ids, null, principal == null ? "" : principal.username());
        List<OpsService.CancelItem> items = new ArrayList<>(blocked);
        items.addAll(res.items());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cancelled", res.cancelled());
        result.put("failed", res.failed() + blocked.size());
        result.put("items", items);
        return ResponseEntity.ok(Map.of("result", result));
    }

    /** 删除已结束的任务；未结束返回 409。 */
    @DeleteMapping("/api/v1/ops/tasks/{id}")
    @RequirePermission("ops:exec")
    public ResponseEntity<?> delete(@PathVariable String id,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        OpsTask t = ops.store().get(id);
        if (t == null || !canSee(principal, t)) {
            return ResponseEntity.status(404).body(Map.of("error", "任务不存在"));
        }
        try {
            ops.delete(id);
            return ResponseEntity.ok(Map.of("deleted", id));
        } catch (OpsService.NotTerminalException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** 记录单任务创建审计与日志（审计失败不阻断任务创建）。 */
    private void recordCreateAudit(HttpServletRequest request, AuthPrincipal principal,
                                   OpsTask task, String reason) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = principal == null || principal.username() == null ? "" : principal.username();
            e.method = request == null ? "POST" : request.getMethod();
            e.path = request == null ? "/api/v1/ops/tasks" : request.getRequestURI();
            e.status = 201;
            e.remoteIP = clientIP(request);
            e.succeeded = true;
            e.category = "ops";
            e.action = "create:" + task.kind;
            e.detail = "节点 " + task.node + " 下发动作 " + task.kind + "（任务 " + task.id
                    + reasonSuffix(reason) + "）";
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断任务创建
        }
        LOG.info("已创建操作任务: id={}, node={}, kind={}, operator={}",
                task.id, task.node, task.kind, principal == null ? "" : principal.username());
    }

    /** 记录批量任务创建审计与日志（审计失败不阻断任务创建）。 */
    private void recordBatchAudit(HttpServletRequest request, AuthPrincipal principal,
                                  OpsService.BatchResult result, int total, int created,
                                  int failed, String reason) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = principal == null || principal.username() == null ? "" : principal.username();
            e.method = request == null ? "POST" : request.getMethod();
            e.path = request == null ? "/api/v1/ops/tasks/batch" : request.getRequestURI();
            e.status = 201;
            e.remoteIP = clientIP(request);
            e.succeeded = true;
            e.category = "ops";
            e.action = "create-batch:" + result.kind();
            e.detail = "批量下发 " + result.kind() + "：目标 " + total + " 台，成功 " + created
                    + "、失败 " + failed + "（批次 " + result.batchId() + reasonSuffix(reason) + "）";
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断任务创建
        }
        LOG.info("已创建批量操作任务: batch={}, kind={}, total={}, created={}, failed={}, operator={}",
                result.batchId(), result.kind(), total, created, failed,
                principal == null ? "" : principal.username());
    }

    /** 拼接原因说明后缀。 */
    private static String reasonSuffix(String reason) {
        return reason == null || reason.isBlank() ? "" : "，原因：" + reason.strip();
    }

    /** 提取客户端 IP（去除 IPv6 方括号/端口形态中的端口部分）。 */
    private static String clientIP(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String addr = request.getRemoteAddr();
        if (addr == null) {
            return "";
        }
        addr = addr.strip();
        int colon = addr.lastIndexOf(':');
        if (colon > 0 && addr.indexOf(':') == colon && colon < addr.length() - 1) {
            return addr.substring(0, colon);
        }
        return addr;
    }

    /** 补齐动作标题与只读标记供响应展示。 */
    private OpsTask view(OpsTask t) {
        OpsAction a = OpsCatalog.find(t.kind);
        if (a != null) {
            t.title = a.title();
            t.readOnly = a.readOnly();
        }
        return t;
    }

    /** 判断节点是否存在且对当前主体可见。 */
    private boolean visible(AuthPrincipal p, String node) {
        if (node == null || node.isBlank()) return false;
        Node n = nodes.get(node).orElse(null);
        if (n == null) return false;
        return p == null || p.isGlobal() || p.canAccessGroup(n.group);
    }

    /** 判断任务所属节点是否对当前主体可见。 */
    private boolean canSee(AuthPrincipal p, OpsTask t) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        if (t.node == null) {
            return false;
        }
        Node n = nodes.get(t.node).orElse(null);
        return n != null && n.group != null && p.canAccessGroup(n.group);
    }

    /** 创建单节点任务请求体。 */
    public record CreateTaskRequest(String node, String kind, Map<String, String> params, String reason) {
    }

    /** 批量创建任务请求体。 */
    public record CreateBatchRequest(List<String> nodes, String kind, Map<String, String> params, String reason) {
    }

    /** 取消任务请求体（ids 与 batchId 二选一）。 */
    public record CancelRequest(List<String> ids, String batchId) {
    }
}
