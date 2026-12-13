package com.inspur.beichen.ops;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class OpsController {

    private final OpsService ops;
    private final NodeRegistry nodes;

    public OpsController(OpsService ops, NodeRegistry nodes) {
        this.ops = ops;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/ops/actions")
    @RequirePermission("ops:read")
    public ResponseEntity<?> actions(@RequestParam(required = false) String node,
                                     @RequestParam(name = "nodes", required = false) String nodesParam,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("actions", ops.actions());
        body.put("permissions", Map.of("read", "ops:read", "exec", "ops:exec"));
        body.put("dangerRules", List.of());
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
        try {
            OpsTask t = ops.create(req.node(), req.kind(), req.params(),
                    principal == null ? "" : principal.username(), request.getRemoteAddr(), req.reason());
            return ResponseEntity.status(201).body(Map.of("task", view(t)));
        } catch (OpsService.UnsupportedActionException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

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
            } else {
                eligible.add(n);
            }
        }
        if (eligible.isEmpty()) {
            return ResponseEntity.status(409).body(Map.of(
                    "error", "没有任何节点可以下发（原因见 items）",
                    "batch", Map.of("batchId", "", "kind", req.kind() == null ? "" : req.kind(),
                            "total", problems.size(), "created", 0, "failed", problems.size(),
                            "items", problems)));
        }
        try {
            OpsService.BatchResult result = ops.createBatch(eligible, req.kind(), req.params(),
                    principal == null ? "" : principal.username(), request.getRemoteAddr(), req.reason());
            List<OpsService.BatchItem> items = new ArrayList<>(problems);
            items.addAll(result.items());
            int created = result.created();
            int failed = items.size() - created;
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

    private OpsTask view(OpsTask t) {
        OpsAction a = OpsCatalog.find(t.kind);
        if (a != null) {
            t.title = a.title();
            t.readOnly = a.readOnly();
        }
        return t;
    }

    private boolean visible(AuthPrincipal p, String node) {
        if (node == null || node.isBlank()) return false;
        Node n = nodes.get(node).orElse(null);
        if (n == null) return false;
        return p == null || p.isGlobal() || p.canAccessGroup(n.group);
    }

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

    public record CreateTaskRequest(String node, String kind, Map<String, String> params, String reason) {
    }

    public record CreateBatchRequest(List<String> nodes, String kind, Map<String, String> params, String reason) {
    }

    public record CancelRequest(List<String> ids, String batchId) {
    }
}
