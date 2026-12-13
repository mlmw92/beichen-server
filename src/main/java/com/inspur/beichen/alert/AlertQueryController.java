package com.inspur.beichen.alert;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警事件查询：活跃（firing）与最近事件，支持节点/实例过滤与资源范围。
 *
 * <p>事件 ID 不落时序库，读取后按 rule|node|instance 派生稳定 ID，
 * 与告警引擎的 firingKey 同一口径，保证详情页与处置接口能对上同一条事件。</p>
 */
@RestController
public class AlertQueryController {

    private static final int DEFAULT_LIMIT = 100;

    private final AlertEventStore events;
    private final RuleStore rules;
    private final NodeRegistry nodes;

    public AlertQueryController(AlertEventStore events, RuleStore rules, NodeRegistry nodes) {
        this.events = events;
        this.rules = rules;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/alerts")
    @RequirePermission("alerts:read")
    public Map<String, Object> list(@RequestParam(required = false) String hostname,
                                    @RequestParam(required = false) String node,
                                    @RequestParam(required = false) String state,
                                    @RequestParam(required = false) String instance,
                                    @RequestParam(required = false) Integer limit,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        String target = hostname != null && !hostname.isBlank() ? hostname : node;
        List<AlertEvent> list = "active".equals(state) || AlertEvent.STATE_FIRING.equals(state)
                ? events.active()
                : events.recent(limit == null || limit <= 0 ? DEFAULT_LIMIT : limit);

        List<AlertEvent> out = new ArrayList<>(list.size());
        for (AlertEvent ev : list) {
            if (target != null && !target.isBlank() && !target.equals(ev.node())) {
                continue;
            }
            if (instance != null && !instance.isBlank() && !instance.equals(ev.instance())) {
                continue;
            }
            if (!visible(principal, ev.node())) {
                continue;
            }
            out.add(withStableId(ev));
        }
        fillRuleTypes(out);
        return Map.of("alerts", out);
    }

    private boolean visible(AuthPrincipal principal, String node) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        String group = nodes.get(node).map(n -> n.group).orElse("");
        return principal.canAccessGroup(group);
    }

    private static AlertEvent withStableId(AlertEvent ev) {
        if (!ev.id().isEmpty()) {
            return ev;
        }
        return ev.withId(ev.ruleId() + "|" + ev.node() + "|" + ev.instance());
    }

    /** 早期事件没有 ruleType：按 ruleId 查一次规则表回填，规则已删除则保持为空。 */
    private void fillRuleTypes(List<AlertEvent> list) {
        boolean need = false;
        for (AlertEvent ev : list) {
            if (ev.ruleType() == null || ev.ruleType().isEmpty()) {
                need = true;
                break;
            }
        }
        if (!need) {
            return;
        }
        Map<String, String> types = new HashMap<>();
        for (AlertRule rule : rules.list()) {
            types.put(rule.id(), rule.type());
        }
        for (int i = 0; i < list.size(); i++) {
            AlertEvent ev = list.get(i);
            if (ev.ruleType() == null || ev.ruleType().isEmpty()) {
                String type = types.get(ev.ruleId());
                if (type != null && !type.isEmpty()) {
                    list.set(i, ev.toBuilder().ruleType(type).build());
                }
            }
        }
    }
}
