package com.inspur.beichen.workbench;

import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.alert.AlertEvent;
import com.inspur.beichen.alert.AlertEventStore;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalController;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 值班台待办聚合：把「需要人做决定才能推进」的待确认告警与待我审批汇总成两段。
 *
 * <p>三条硬要求：available 与 count=0 分开（没权限/未启用审批不等于没人提交）；
 * 单段失败不拖垮整体但失败进 errors（界面不能显示成 0 条）；范围收窄在服务端做。</p>
 */
@RestController
public class WorkbenchController {

    /** 待办条目最多返回条数（count 仍为全部匹配数）。 */
    private static final int MAX_ITEMS = 10;

    /** 告警事件存储。 */
    private final AlertEventStore events;
    /** 告警处置状态存储（可为空，为空时不过滤已认领）。 */
    private final AckStore acks;
    /** 审批单存储。 */
    private final ApprovalStore approvals;
    /** 审批配置存储。 */
    private final ApprovalConfigStore approvalConfig;
    /** 节点注册表（范围过滤）。 */
    private final NodeRegistry nodes;

    /** 注入告警、处置、审批与节点依赖。 */
    public WorkbenchController(AlertEventStore events, AckStore acks, ApprovalStore approvals,
                               ApprovalConfigStore approvalConfig, NodeRegistry nodes) {
        this.events = events;
        this.acks = acks;
        this.approvals = approvals;
        this.approvalConfig = approvalConfig;
        this.nodes = nodes;
    }

    /** 聚合值班台待办：始终返回 alert 与 approval 两段，以及 errors 列表。 */
    @GetMapping("/api/v1/workbench/summary")
    public Map<String, Object> summary(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<Map<String, Object>> todos = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        todos.add(alertSegment(principal, errors));
        todos.add(approvalSegment(principal));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("todos", todos);
        resp.put("errors", errors);
        return resp;
    }

    /** 段 1：待确认告警（活跃且未认领/未关闭），按范围过滤并限制展示条数。 */
    private Map<String, Object> alertSegment(AuthPrincipal principal, List<Map<String, Object>> errors) {
        Map<String, Object> seg = segment("alert");
        // 未启用登录时没有 principal：视为不受限（与范围过滤同一口径）
        if ((principal != null && !principal.hasPermission("alerts:read")) || events == null) {
            seg.put("available", false);
            return seg;
        }
        seg.put("available", true);
        List<AlertEvent> active;
        try {
            active = events.activeWithError();
        } catch (RuntimeException e) {
            // 查询失败不能显示成 0 条：界面据 errors 展示失败
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("kind", "alert");
            err.put("message", "查询活跃告警失败");
            errors.add(err);
            return seg;
        }
        int count = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (AlertEvent ev : active) {
            if (acks != null && acks.isHandled(ev.ruleName(), ev.node(), ev.instance(), ev.startsAt())) {
                continue;
            }
            if (!nodeInScope(principal, ev.node())) {
                continue;
            }
            if (count < MAX_ITEMS) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", eventId(ev));
                item.put("title", ev.ruleName());
                putIfPresent(item, "node", ev.node());
                putIfPresent(item, "instance", ev.instance());
                putIfPresent(item, "severity", ev.severity());
                putIfPresent(item, "message", ev.message());
                if (ev.startsAt() != 0) {
                    item.put("createdAt", ev.startsAt());
                }
                items.add(item);
            }
            count++;
        }
        seg.put("count", count);
        seg.put("items", items);
        return seg;
    }

    /** 段 2：待我审批（别人提交、仍 pending），按范围过滤并排除自己提交的单。 */
    private Map<String, Object> approvalSegment(AuthPrincipal principal) {
        Map<String, Object> seg = segment("approval");
        boolean noPermission = principal != null && !principal.hasPermission("approval:read");
        boolean disabled = approvalConfig == null || !approvalConfig.get().enabled;
        if (noPermission || approvals == null || disabled) {
            seg.put("available", false);
            return seg;
        }
        seg.put("available", true);
        approvals.expireOverdue();
        String me = principal == null || principal.username() == null ? "" : principal.username();
        ApprovalStore.Filter filter = new ApprovalStore.Filter()
                .state(ApprovalStore.STATE_PENDING)
                .excludeRequester(me);
        int count = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (ApprovalRequest req : approvals.list(filter)) {
            if (!ApprovalController.inScope(principal, req, nodes)) {
                continue;
            }
            if (count < MAX_ITEMS) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", req.id);
                item.put("title", req.title);
                putIfPresent(item, "node", req.node);
                if (req.createdAt != 0) {
                    item.put("createdAt", req.createdAt);
                }
                items.add(item);
            }
            count++;
        }
        seg.put("count", count);
        seg.put("items", items);
        return seg;
    }

    /** 构造待办分段骨架，items 始终为非 null 数组。 */
    private static Map<String, Object> segment(String kind) {
        Map<String, Object> seg = new LinkedHashMap<>();
        seg.put("kind", kind);
        seg.put("available", false);
        seg.put("count", 0);
        seg.put("items", new ArrayList<Map<String, Object>>());
        return seg;
    }

    /** 空字符串或 null 不写入（对齐 Go 的 omitempty）。 */
    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isEmpty()) {
            target.put(key, value);
        }
    }

    /** 事件稳定标识：有真实 ID 用真实 ID，否则按 ruleId|node|instance 派生。 */
    private static String eventId(AlertEvent ev) {
        if (!ev.id().isEmpty()) {
            return ev.id();
        }
        return ev.ruleId() + "|" + ev.node() + "|" + ev.instance();
    }

    /** 判断节点是否在主体可访问分组内；未启用认证或全局范围直接放行。 */
    private boolean nodeInScope(AuthPrincipal principal, String node) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        String group = "";
        if (nodes != null && node != null && !node.isEmpty()) {
            group = nodes.get(node).map(n -> n.group == null ? "" : n.group).orElse("");
        }
        return principal.canAccessGroup(group);
    }
}
