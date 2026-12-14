package com.inspur.beichen.alert;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警统计看板：活跃数、抑制数、24 小时状态/级别分布与 Top 规则。
 * 统计口径与告警列表一致：只统计当前用户资源范围内可见节点的事件。
 */
@RestController
public class AlertStatsController {

    private static final int RECENT_LIMIT = 200;
    private static final long DAY_MS = 24 * 3600_000L;

    private final AlertEventStore events;
    private final NodeRegistry nodes;

    public AlertStatsController(AlertEventStore events, NodeRegistry nodes) {
        this.events = events;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/alerts/stats")
    @RequirePermission("alerts:read")
    public ResponseEntity<?> stats(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
            AuthPrincipal principal) {
        List<AlertEvent> active = new ArrayList<>();
        for (AlertEvent e : events.active()) {
            if (visible(principal, e.node())) {
                active.add(e);
            }
        }
        long cutoff = System.currentTimeMillis() - DAY_MS;
        List<AlertEvent> recent = new ArrayList<>();
        for (AlertEvent e : events.recent(RECENT_LIMIT)) {
            if (e.isTest() || !visible(principal, e.node())) {
                continue;
            }
            long ts = e.eventTime();
            if (ts >= cutoff) {
                recent.add(e);
            }
        }

        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        bySeverity.put("critical", 0);
        bySeverity.put("warning", 0);
        bySeverity.put("info", 0);
        Map<String, Integer> byState = new LinkedHashMap<>();
        byState.put("firing", 0);
        byState.put("resolved", 0);
        Map<String, RuleStat> totals = new LinkedHashMap<>();
        int suppressed = 0;

        for (AlertEvent e : active) {
            if (e.isSuppressed()) {
                suppressed++;
            }
            bySeverity.merge(e.severity(), 1, Integer::sum);
        }
        for (AlertEvent e : recent) {
            byState.merge(e.state(), 1, Integer::sum);
            RuleStat stat = totals.computeIfAbsent(e.ruleId(),
                    k -> new RuleStat(e.ruleId(), e.ruleName()));
            stat.total++;
            if (AlertEvent.STATE_FIRING.equals(e.state())) {
                stat.firing++;
            }
        }
        List<RuleStat> top = new ArrayList<>(totals.values());
        top.sort(Comparator.comparingInt((RuleStat s) -> s.total).reversed());
        if (top.size() > 10) {
            top = new ArrayList<>(top.subList(0, 10));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("firing", active.size());
        body.put("suppressed", suppressed);
        body.put("total", recent.size());
        body.put("bySeverity", bySeverity);
        body.put("byState", byState);
        body.put("topRules", top);
        return ResponseEntity.ok(body);
    }

    private boolean visible(AuthPrincipal principal, String node) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        String group = nodes.get(node).map(n -> n.group).orElse("");
        return principal.canAccessGroup(group);
    }

    /** 统计用的规则汇总项；字段名与 Go 版一致（ruleId/name/total/firing）。 */
    public static class RuleStat {
        private final String ruleId;
        private final String name;
        private int total;
        private int firing;

        RuleStat(String ruleId, String name) {
            this.ruleId = ruleId;
            this.name = name;
        }

        public String getRuleId() {
            return ruleId;
        }

        public String getName() {
            return name;
        }

        public int getTotal() {
            return total;
        }

        public int getFiring() {
            return firing;
        }
    }
}
