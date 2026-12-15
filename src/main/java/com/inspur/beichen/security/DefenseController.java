package com.inspur.beichen.security;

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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * 受控 fail2ban 入侵防御接口：各节点防护状态、下发 enable/disable/status 任务与任务列表。
 *
 * <p>启用审批后，{@code enable}/{@code disable} 会先登记审批单并返回 202；{@code status}
 * 是只读查询，刻意不拦，避免排障查询也被审批拖慢、促使人绕开审批。</p>
 */
@RestController
public class DefenseController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(DefenseController.class);
    /** 动作：启用防护。 */
    private static final String ACTION_ENABLE = "enable";
    /** 动作：停用防护。 */
    private static final String ACTION_DISABLE = "disable";
    /** 动作：查询状态。 */
    private static final String ACTION_STATUS = "status";

    /** 安全存储。 */
    private final SecurityStore security;
    /** 防护任务存储。 */
    private final DefenseStore defense;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 审计存储。 */
    private final AuditStore audit;
    /** 时钟。 */
    private final LongSupplier clock;
    /** 审批门禁。 */
    private final ApprovalGate approvalGate;

    /** 构造器，注入安全存储、防御存储、节点注册表、审计存储与审批门禁（使用系统时钟）。 */
    @Autowired
    public DefenseController(SecurityStore security, DefenseStore defense,
                             NodeRegistry nodes, AuditStore audit, ApprovalGate approvalGate) {
        this(security, defense, nodes, audit, System::currentTimeMillis, approvalGate);
    }

    /** 构造器，注入安全存储、防御存储、节点注册表与审计存储（使用系统时钟，无审批门禁）。 */
    public DefenseController(SecurityStore security, DefenseStore defense,
                             NodeRegistry nodes, AuditStore audit) {
        this(security, defense, nodes, audit, System::currentTimeMillis, null);
    }

    /** 构造器，注入安全存储、防御存储、节点注册表、审计存储与自定义时钟。 */
    public DefenseController(SecurityStore security, DefenseStore defense,
                             NodeRegistry nodes, AuditStore audit, LongSupplier clock) {
        this(security, defense, nodes, audit, clock, null);
    }

    /** 构造器，注入全部依赖，包括自定义时钟与审批门禁。 */
    public DefenseController(SecurityStore security, DefenseStore defense,
                             NodeRegistry nodes, AuditStore audit, LongSupplier clock,
                             ApprovalGate approvalGate) {
        this.security = security;
        this.defense = defense;
        this.nodes = nodes;
        this.audit = audit;
        this.clock = clock;
        this.approvalGate = approvalGate;
    }

    /** 列出所有可见节点的防护状态（已上报状态 + 仅有能力声明的节点补空状态）。 */
    @GetMapping("/api/v1/security/defense/status")
    @RequirePermission("security:read")
    public ResponseEntity<?> statuses(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Map<String, Boolean> caps = defense.allCaps();
        List<DefenseStatus> all = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        if (security != null) {
            for (DefenseStatus st : security.listDefenseStatus()) {
                all.add(st);
                seen.add(st.node);
            }
        }
        for (String node : caps.keySet()) {
            if (!seen.contains(node)) {
                DefenseStatus synthetic = new DefenseStatus();
                synthetic.node = node;
                all.add(synthetic);
            }
        }
        List<Map<String, Object>> views = new ArrayList<>();
        for (DefenseStatus st : all) {
            if (!isNodeVisible(principal, st.node)) {
                continue;
            }
            views.add(view(st, caps));
        }
        return ResponseEntity.ok(Map.of("statuses", views));
    }

    /** 查询单个节点的防护状态（无记录时返回默认空状态）。 */
    @GetMapping("/api/v1/security/defense/status/{node}")
    @RequirePermission("security:read")
    public ResponseEntity<?> status(
            @PathVariable String node,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        ResponseEntity<?> denied = checkPathNodeScope(principal, node, "security:read");
        if (denied != null) {
            return denied;
        }
        DefenseStatus st = security == null ? null : security.getDefenseStatus(node);
        if (st == null) {
            st = new DefenseStatus();
            st.node = node;
        }
        return ResponseEntity.ok(view(st, defense.allCaps()));
    }

    /**
     * 向节点下发 enable/disable/status 防护指令：校验节点在线与 Agent 能力；
     * 写动作经审批门禁（返回 202）后创建任务，并记录审计与日志。
     */
    @PostMapping("/api/v1/security/defense/{node}/{action}")
    @RequirePermission("security:write")
    public ResponseEntity<?> action(
            @PathVariable String node,
            @PathVariable String action,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal,
            HttpServletRequest request) {
        ResponseEntity<?> denied = checkPathNodeScope(principal, node, "security:write");
        if (denied != null) {
            return denied;
        }
        if (node == null || node.isBlank() || action == null || action.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少节点或动作参数"));
        }
        String act = action.toLowerCase(Locale.ROOT);
        if (!ACTION_ENABLE.equals(act) && !ACTION_DISABLE.equals(act) && !ACTION_STATUS.equals(act)) {
            return ResponseEntity.badRequest().body(Map.of("error", "不支持的动作，仅支持 enable/disable/status"));
        }
        Node nd = nodes.get(node).orElse(null);
        if (nd == null) {
            return ResponseEntity.status(404).body(Map.of("error", "节点不存在"));
        }
        if (!"online".equals(nd.status)) {
            return ResponseEntity.badRequest().body(Map.of("error", "节点当前不在线，无法下发防护指令"));
        }
        if (!defense.getCap(node)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "节点 Agent 不支持防护指令，请先升级 Agent");
            body.put("needAgentUpgrade", true);
            return ResponseEntity.status(409).body(body);
        }

        // 双人复核：封禁/解封会改变目标机器状态；status 是只读查询，不拦。
        if (!ACTION_STATUS.equals(act) && approvalGate != null) {
            ApprovalRequest approval = new ApprovalRequest();
            approval.node = node;
            approval.extra = Map.of("action", act);
            approval.title = "入侵防御处置 " + act + " @ " + node;
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_DEFENSE, "", true, approval);
            if (pending != null) {
                return pending;
            }
        }

        String operatorIP = clientIP(request);
        String operator = principal == null || principal.username() == null ? "" : principal.username();

        List<String> ignoreIPs = new ArrayList<>();
        ignoreIPs.add("127.0.0.1");
        ignoreIPs.add("::1");
        if (!operatorIP.isEmpty()) {
            ignoreIPs.add(normalizeWhitelistIP(operatorIP));
        }

        DefenseCommand cmd = new DefenseCommand();
        cmd.id = genDefenseTaskId(node);
        cmd.type = act;
        cmd.node = node;
        cmd.ignoreIPs = ignoreIPs;
        cmd.createdAt = clock.getAsLong();
        DefenseTask task = defense.create(cmd, operator, operatorIP);

        if (audit != null) {
            try {
                AuditEvent e = new AuditEvent();
                e.user = operator;
                e.method = request == null ? "POST" : request.getMethod();
                e.path = request == null ? "/api/v1/security/defense/" + node + "/" + act : request.getRequestURI();
                e.status = 202;
                e.remoteIP = operatorIP;
                e.succeeded = true;
                e.category = "security";
                e.action = "intrusion_defense:" + act;
                e.detail = "节点 " + node + " 防护任务已创建，任务ID " + task.id
                        + "，白名单 " + String.join(",", ignoreIPs);
                audit.record(e);
            } catch (RuntimeException ignored) {
                // 审计失败不阻断任务创建
            }
        }
        LOG.info("创建防护任务: node={}, action={}, id={}, operator={}, ip={}",
                node, act, task.id, operator, operatorIP);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", task.id);
        view.put("node", task.node);
        view.put("type", task.type);
        view.put("state", task.state);
        view.put("createdAt", task.createdAt);
        view.put("expiresAt", task.expiresAt);
        view.put("operator", task.operator);
        view.put("operatorIP", task.operatorIP);
        return ResponseEntity.status(202).body(Map.of("task", view));
    }

    /** 列出可见节点的防护任务（可按节点过滤）。 */
    @GetMapping("/api/v1/security/defense/tasks")
    @RequirePermission("security:read")
    public ResponseEntity<?> tasks(
            @RequestParam(required = false) String node,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        return ResponseEntity.ok(Map.of("tasks", visibleTasks(node, principal)));
    }

    /** 列出指定节点的防护任务。 */
    @GetMapping("/api/v1/security/defense/tasks/{node}")
    @RequirePermission("security:read")
    public ResponseEntity<?> tasksByNode(
            @PathVariable String node,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        ResponseEntity<?> denied = checkPathNodeScope(principal, node, "security:read");
        if (denied != null) {
            return denied;
        }
        return ResponseEntity.ok(Map.of("tasks", visibleTasks(node, principal)));
    }

    /** 按节点权限过滤任务列表。 */
    private List<DefenseTask> visibleTasks(String node, AuthPrincipal principal) {
        List<DefenseTask> tasks = defense.list(node == null ? null : node);
        List<DefenseTask> out = new ArrayList<>();
        for (DefenseTask t : tasks) {
            if (isNodeVisible(principal, t.node)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 构造防护状态对外视图（省略空字段，补全节点 IP/显示名与 Agent 能力标记）。 */
    private Map<String, Object> view(DefenseStatus st, Map<String, Boolean> caps) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("node", st.node);
        view.put("supported", st.supported);
        view.put("installed", st.installed);
        view.put("running", st.running);
        view.put("managedJail", st.managedJail);
        if (st.jails != null && !st.jails.isEmpty()) {
            view.put("jails", st.jails);
        }
        if (st.bannedIps != null && !st.bannedIps.isEmpty()) {
            view.put("bannedIps", st.bannedIps);
        }
        if (st.firewallAction != null && !st.firewallAction.isEmpty()) {
            view.put("firewallAction", st.firewallAction);
        }
        view.put("firewallVerified", st.firewallVerified);
        if (st.message != null && !st.message.isEmpty()) {
            view.put("message", st.message);
        }
        view.put("updatedAt", st.updatedAt);
        view.put("agentSupported", Boolean.TRUE.equals(caps.get(st.node)));
        Node nd = st.node == null ? null : nodes.get(st.node).orElse(null);
        if (nd != null) {
            if (nd.ip != null && !nd.ip.isEmpty()) {
                view.put("nodeIp", nd.ip);
            }
            if (nd.displayName != null && !nd.displayName.isEmpty()) {
                view.put("displayName", nd.displayName);
            }
        }
        return view;
    }

    /** 校验路径中的节点是否在主体可访问分组内；未注册节点交给后续逻辑处理。 */
    private ResponseEntity<?> checkPathNodeScope(AuthPrincipal p, String node, String permission) {
        if (p == null || p.isGlobal() || node == null || node.isEmpty()) {
            return null;
        }
        Node nd = nodes.get(node).orElse(null);
        if (nd == null) {
            // 未注册节点交给 handler 返回默认状态或 404，避免 403/404 暴露节点存在性
            return null;
        }
        if (p.canAccessGroup(nd.group)) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "无权访问该节点分组");
        body.put("permission", permission);
        body.put("group", nd.group == null ? "" : nd.group);
        return ResponseEntity.status(403).body(body);
    }

    /** 判断节点是否对主体可见。 */
    private boolean isNodeVisible(AuthPrincipal p, String node) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        if (node == null || node.isEmpty()) {
            return false;
        }
        Node nd = nodes.get(node).orElse(null);
        return nd != null && p.canAccessGroup(nd.group);
    }

    /** 生成防护任务 ID（dfn-<nanoTime>-<随机数>）。 */
    static String genDefenseTaskId(String node) {
        return String.format("dfn-%d-%06x", System.nanoTime(),
                ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
    }

    /** 提取请求来源 IP（仅 RemoteAddr，不信任自定义转发头），去掉可能的端口。 */
    static String clientIP(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String addr = request.getRemoteAddr();
        if (addr == null) {
            return "";
        }
        addr = addr.strip();
        if (addr.startsWith("[")) {
            int end = addr.indexOf(']');
            if (end > 0 && end + 1 < addr.length() && addr.charAt(end + 1) == ':') {
                return addr.substring(1, end);
            }
        }
        int colon = addr.lastIndexOf(':');
        if (colon > 0 && addr.indexOf(':') == colon && colon < addr.length() - 1) {
            return addr.substring(0, colon);
        }
        return addr;
    }

    /** 规整白名单 IP：剔除端口与代理链，仅保留首个地址。 */
    static String normalizeWhitelistIP(String ip) {
        if (ip == null) {
            return "";
        }
        String out = ip.strip();
        int i = out.lastIndexOf(':');
        if (i >= 0) {
            if (out.substring(0, i).indexOf(':') < 0) {
                out = out.substring(0, i);
            } else if (out.startsWith("[")) {
                int end = out.indexOf(']');
                if (end > 0) {
                    out = out.substring(1, end);
                }
            }
        }
        return out;
    }
}
