package com.inspur.beichen.approval;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.ops.OpsCatalog;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 高风险操作双人复核：列表、详情、批准即执行、驳回、撤回与开关配置。 */
@RestController
public class ApprovalController {

    public record Decision(String note) {
    }

    private final ApprovalStore store;
    private final ApprovalConfigStore configStore;
    private final ApprovalExecutor executor;
    private final NodeRegistry nodes;
    private final AuditStore audit;

    public ApprovalController(ApprovalStore store, ApprovalConfigStore configStore,
                              ApprovalExecutor executor, NodeRegistry nodes, AuditStore audit) {
        this.store = store;
        this.configStore = configStore;
        this.executor = executor;
        this.nodes = nodes;
        this.audit = audit;
    }

    @GetMapping("/api/v1/approvals")
    @RequirePermission("approval:read")
    public ResponseEntity<?> list(@RequestParam(required = false) String box,
                                  @RequestParam(required = false) String state,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        store.expireOverdue();
        String me = principal == null || principal.username() == null ? "" : principal.username();
        ApprovalStore.Filter filter = new ApprovalStore.Filter();
        if ("mine".equals(box)) {
            filter.requester = me;
        } else {
            filter.excludeRequester = me;
            if (state == null || state.isBlank()) {
                filter.state = ApprovalStore.STATE_PENDING;
            }
        }
        if (state != null && !state.isBlank()) {
            filter.state = state.strip();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (ApprovalRequest req : store.list(filter)) {
            if (!inScope(principal, req)) {
                continue;
            }
            out.add(ApprovalViews.view(req, me, now));
        }
        ApprovalConfig cfg = configStore.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("approvals", out);
        body.put("enabled", cfg.enabled);
        body.put("config", cfg);
        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/v1/approvals/{id}")
    @RequirePermission("approval:read")
    public ResponseEntity<?> get(@PathVariable String id,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                 AuthPrincipal principal) {
        ApprovalRequest req = store.get(id);
        if (req == null || !inScope(principal, req)) {
            return ResponseEntity.status(404).body(Map.of("error", "审批单不存在"));
        }
        return ResponseEntity.ok(Map.of("approval",
                ApprovalViews.view(req, principal == null ? "" : principal.username(),
                        System.currentTimeMillis())));
    }

    @PostMapping("/api/v1/approvals/{id}/approve")
    @RequirePermission("approval:approve")
    public ResponseEntity<?> approve(@PathVariable String id,
                                     @RequestBody(required = false) Decision body,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal,
                                     HttpServletRequest request) {
        ApprovalRequest req = store.get(id);
        if (req == null || !inScope(principal, req)) {
            return ResponseEntity.status(404).body(Map.of("error", "审批单不存在"));
        }
        ResponseEntity<?> denied = canApprove(principal, req, request);
        if (denied != null) {
            return denied;
        }
        String note = body == null || body.note() == null ? "" : body.note().strip();
        ApprovalRequest decided;
        try {
            decided = store.decide(id, username(principal), true, note);
        } catch (ApprovalStore.ApprovalException e) {
            return mapError(e, principal, request);
        }

        String taskId = "";
        RuntimeException execErr = null;
        try {
            taskId = executor.execute(decided);
        } catch (RuntimeException e) {
            execErr = e;
        }
        ApprovalRequest finalReq;
        try {
            finalReq = store.markExecuted(id, taskId, execErr);
        } catch (RuntimeException e) {
            finalReq = decided;
        }

        if (audit != null) {
            try {
                String detail = "批准 " + id + "（" + decided.title + "）："
                        + ApprovalGate.targetsText(decided) + ApprovalGate.reasonText(decided.reason);
                if (execErr != null) {
                    detail += "；执行失败：" + execErr.getMessage();
                } else if (!taskId.isEmpty()) {
                    detail += "；已下发任务 " + taskId;
                }
                AuditEvent e = new AuditEvent();
                e.user = username(principal);
                e.method = request == null ? "POST" : request.getMethod();
                e.path = request == null ? "" : request.getRequestURI();
                e.status = 200;
                e.remoteIP = ApprovalGate.clientIP(request);
                e.succeeded = execErr == null;
                e.category = "approval";
                e.action = "approve";
                e.detail = detail;
                audit.record(e);
            } catch (RuntimeException ignored) {
                // 审计失败不阻断审批结果
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("approval", ApprovalViews.view(finalReq, username(principal), System.currentTimeMillis()));
        if (execErr != null) {
            resp.put("error", "审批已通过，但动作下发失败：" + execErr.getMessage());
        }
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/api/v1/approvals/{id}/reject")
    @RequirePermission("approval:approve")
    public ResponseEntity<?> reject(@PathVariable String id,
                                    @RequestBody(required = false) Decision body,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        ApprovalRequest req = store.get(id);
        if (req == null || !inScope(principal, req)) {
            return ResponseEntity.status(404).body(Map.of("error", "审批单不存在"));
        }
        ResponseEntity<?> denied = canApprove(principal, req, request);
        if (denied != null) {
            return denied;
        }
        String note = body == null || body.note() == null ? "" : body.note().strip();
        if (note.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "驳回必须填写理由"));
        }
        ApprovalRequest decided;
        try {
            decided = store.decide(id, username(principal), false, note);
        } catch (ApprovalStore.ApprovalException e) {
            return mapError(e, principal, request);
        }
        recordDecision(request, principal, "reject",
                "驳回 " + id + "（" + decided.title + "）：" + note, true);
        return ResponseEntity.ok(Map.of("approval",
                ApprovalViews.view(decided, username(principal), System.currentTimeMillis())));
    }

    @PostMapping("/api/v1/approvals/{id}/cancel")
    @RequirePermission("approval:read")
    public ResponseEntity<?> cancel(@PathVariable String id,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        ApprovalRequest req = store.get(id);
        String actor = username(principal);
        // 别人的单子连存在性都不该暴露
        if (req == null || !actor.equals(req.requester)) {
            return ResponseEntity.status(404).body(Map.of("error", "审批单不存在"));
        }
        ApprovalRequest cancelled;
        try {
            cancelled = store.cancel(id, actor);
        } catch (ApprovalStore.ApprovalException e) {
            return mapError(e, principal, request);
        }
        recordDecision(request, principal, "cancel", "撤回 " + id + "（" + cancelled.title + "）", true);
        return ResponseEntity.ok(Map.of("approval",
                ApprovalViews.view(cancelled, actor, System.currentTimeMillis())));
    }

    @GetMapping("/api/v1/approvals/config")
    @RequirePermission("approval:read")
    public ResponseEntity<?> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("config", configStore.get());
        body.put("entries", entryViews());
        return ResponseEntity.ok(body);
    }

    @PutMapping("/api/v1/approvals/config")
    @RequirePermission("approval:manage")
    public ResponseEntity<?> saveConfig(@RequestBody ApprovalConfig cfg,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                        AuthPrincipal principal,
                                        HttpServletRequest request) {
        List<String> bad = unknownEntries(cfg == null ? null : cfg.requireFor);
        if (!bad.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "不认识的入口：" + String.join("、", bad) + "（可用：内置入口或 ops:<动作名>）"));
        }
        ApprovalConfig next = cfg == null ? ApprovalConfig.defaultConfig() : cfg;
        configStore.set(next);
        ApprovalConfig saved = configStore.get();
        recordDecision(request, principal, "config",
                "审批配置：enabled=" + saved.enabled + "，范围=" + saved.requireFor
                        + "，有效期=" + saved.ttlMinutes + " 分钟", true);
        return ResponseEntity.ok(Map.of("config", saved));
    }

    private ResponseEntity<?> canApprove(AuthPrincipal principal, ApprovalRequest req,
                                         HttpServletRequest request) {
        if (principal == null) {
            return null;
        }
        if (!principal.hasPermission("approval:approve")) {
            return ResponseEntity.status(403).body(Map.of("error", "缺少 approval:approve 权限"));
        }
        String perm = ApprovalConfig.underlyingPerm(req.kind);
        if (perm.isEmpty() || principal.hasPermission(perm)) {
            return null;
        }
        return ResponseEntity.status(403).body(Map.of(
                "error", "批准该动作还需要它本身的权限（" + perm
                        + "）：只会点批准的角色不能批准自己都做不到的事",
                "permission", perm));
    }

    private ResponseEntity<?> mapError(ApprovalStore.ApprovalException e, AuthPrincipal principal,
                                       HttpServletRequest request) {
        return switch (e.kind()) {
            case NOT_FOUND -> ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
            case SELF_APPROVAL -> {
                recordDecision(request, principal, "deny-self-approval",
                        "尝试批准自己提交的申请，已拒绝", false);
                yield ResponseEntity.status(403).body(Map.of("error", e.getMessage()));
            }
            case NOT_REQUESTER -> ResponseEntity.status(403).body(Map.of("error", e.getMessage()));
            case EXPIRED, NOT_PENDING -> ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        };
    }

    private void recordDecision(HttpServletRequest request, AuthPrincipal principal, String action,
                                String detail, boolean succeeded) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = username(principal);
            e.method = request == null ? "POST" : request.getMethod();
            e.path = request == null ? "" : request.getRequestURI();
            e.status = succeeded ? 200 : 403;
            e.remoteIP = ApprovalGate.clientIP(request);
            e.succeeded = succeeded;
            e.category = "approval";
            e.action = action;
            e.detail = detail;
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断审批流程
        }
    }

    private boolean inScope(AuthPrincipal principal, ApprovalRequest req) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        List<String> targets = req.targets();
        if (targets.isEmpty()) {
            return false;
        }
        for (String name : targets) {
            Node node = nodes.get(name).orElse(null);
            if (node == null || !principal.canAccessGroup(node.group)) {
                return false;
            }
        }
        return true;
    }

    private static String username(AuthPrincipal principal) {
        return principal == null || principal.username() == null ? "" : principal.username();
    }

    private static List<Map<String, String>> entryViews() {
        List<Map<String, String>> out = new ArrayList<>();
        for (String entry : ApprovalConfig.knownEntries()) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("value", entry);
            item.put("label", ApprovalConfig.entryLabel(entry));
            item.put("permission", ApprovalConfig.underlyingPerm(entry));
            out.add(item);
        }
        return out;
    }

    static List<String> unknownEntries(List<String> entries) {
        List<String> bad = new ArrayList<>();
        if (entries == null) {
            return bad;
        }
        List<String> known = ApprovalConfig.knownEntries();
        for (String raw : entries) {
            if (raw == null) {
                continue;
            }
            String e = raw.strip();
            if (e.isEmpty() || known.contains(e)) {
                continue;
            }
            if (e.startsWith("ops:")) {
                String kind = e.substring(4);
                if (!kind.isEmpty() && !"write".equals(kind) && OpsCatalog.find(kind) != null) {
                    continue;
                }
            }
            bad.add(e);
        }
        return bad;
    }
}
