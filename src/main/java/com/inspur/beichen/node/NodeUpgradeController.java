package com.inspur.beichen.node;

import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 节点 Agent 在线升级：标记节点待升级，Agent 下次上报时收到 upgrade 指令并自升级。
 * 开启审批后登记审批单并返回 202，批准后由审批执行器重新解析 CDN 摘要并标记升级。
 */
@RestController
public class NodeUpgradeController {

    /**
     * 批量升级请求体。
     *
     * @param names 待升级节点主机名列表
     */
    public record BatchRequest(List<String> names) {
    }

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** Agent 升级服务。 */
    private final AgentUpgradeService upgrade;
    /** 审批门禁；为 null 表示不启用审批。 */
    private final ApprovalGate approvalGate;

    /** 注入节点注册表、升级服务与审批门禁。 */
    public NodeUpgradeController(NodeRegistry nodes, AgentUpgradeService upgrade,
                                 ApprovalGate approvalGate) {
        this.nodes = nodes;
        this.upgrade = upgrade;
        this.approvalGate = approvalGate;
    }

    /**
     * 单节点升级：校验节点存在与访问范围，解析 CDN 摘要后经审批门禁，
     * 通过（或无需审批）则加入升级队列。
     */
    @PostMapping("/api/v1/nodes/{name}/upgrade")
    @RequirePermission("agent:upgrade")
    public ResponseEntity<?> upgradeNode(@PathVariable String name,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal,
                                         HttpServletRequest request) {
        Node nd = nodes.get(name).orElse(null);
        if (nd == null) {
            return ResponseEntity.status(404).body(Map.of("error", "node not found"));
        }
        if (principal != null && !principal.isGlobal() && !principal.canAccessGroup(nd.group)) {
            return ResponseEntity.status(403).body(Map.of("error", "无权操作该节点"));
        }
        // CDN 缺失当场报错，避免把注定失败的单子推给审批人。
        String targetSha;
        try {
            targetSha = upgrade.targetSha(nd);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        if (approvalGate != null) {
            ApprovalRequest approval = new ApprovalRequest();
            approval.node = nd.hostname;
            approval.extra = new LinkedHashMap<>();
            approval.extra.put("arch", nd.arch == null ? "" : nd.arch);
            approval.extra.put("targetSHA", targetSha);
            approval.title = "升级 Agent @ " + nd.hostname;
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_AGENT_UPGRADE, "", true, approval);
            if (pending != null) {
                return pending;
            }
        }
        upgrade.queueUpgrade(nd.hostname, targetSha);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("message", "升级任务已下发，等待 Agent 下次心跳时执行");
        return ResponseEntity.ok(body);
    }

    /**
     * 批量升级：先校验受限身份是否有越权分组，再整体走一次审批；
     * 逐节点处理，节点不存在记为 not_found，缺少对应架构二进制记为 no_binary，其余入队。
     */
    @PostMapping("/api/v1/nodes/upgrade")
    @RequirePermission("agent:upgrade")
    public ResponseEntity<?> upgradeBatch(@RequestBody(required = false) BatchRequest req,
                                          @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                          AuthPrincipal principal,
                                          HttpServletRequest request) {
        if (req == null || req.names() == null || req.names().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "names is empty"));
        }
        List<String> names = req.names();
        List<String> denied = deniedGroups(principal, names);
        if (!denied.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "部分节点不在您的资源范围内");
            body.put("groups", denied);
            return ResponseEntity.status(403).body(body);
        }
        if (approvalGate != null) {
            ApprovalRequest approval = new ApprovalRequest();
            approval.node = names.get(0);
            approval.nodes = new ArrayList<>(names);
            approval.title = "批量升级 Agent @ " + names.size() + " 个节点";
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_AGENT_UPGRADE, "", true, approval);
            if (pending != null) {
                return pending;
            }
        }
        List<Map<String, String>> details = new ArrayList<>();
        int queued = 0;
        int skipped = 0;
        for (String name : names) {
            Node nd = nodes.get(name).orElse(null);
            if (nd == null) {
                Map<String, String> d = new LinkedHashMap<>();
                d.put("name", name);
                d.put("status", "not_found");
                details.add(d);
                skipped++;
                continue;
            }
            String targetSha;
            try {
                targetSha = upgrade.targetSha(nd);
            } catch (IllegalArgumentException e) {
                Map<String, String> d = new LinkedHashMap<>();
                d.put("name", name);
                d.put("status", "no_binary");
                d.put("arch", nd.arch == null ? "" : nd.arch);
                details.add(d);
                skipped++;
                continue;
            }
            upgrade.queueUpgrade(name, targetSha);
            Map<String, String> d = new LinkedHashMap<>();
            d.put("name", name);
            d.put("status", "queued");
            details.add(d);
            queued++;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("queued", queued);
        body.put("skipped", skipped);
        body.put("details", details);
        return ResponseEntity.ok(body);
    }

    /** 返回受限身份无权访问的节点分组集合；全局身份或未知节点不产生拒绝项。 */
    private List<String> deniedGroups(AuthPrincipal principal, List<String> names) {
        if (principal == null || principal.isGlobal()) {
            return List.of();
        }
        Set<String> groups = new LinkedHashSet<>();
        // 与 Go 版一致：仅对已存在节点的分组做范围校验，不存在的节点按 not_found 跳过。
        for (String name : names) {
            if (name == null) {
                continue;
            }
            Node nd = nodes.get(name).orElse(null);
            if (nd == null) {
                continue;
            }
            String group = nd.group == null ? "" : nd.group;
            if (!principal.canAccessGroup(group)) {
                groups.add(group);
            }
        }
        return new ArrayList<>(groups);
    }
}
