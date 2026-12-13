package com.inspur.beichen.alert;

import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 阈值告警评估：逐节点 × 实例比较指标与阈值，条件持续 for 时长后触发，条件消失后恢复。
 *
 * <p>本轮只覆盖传统阈值规则（type 为空或 threshold）；主机离线、服务离线、
 * 主从切换、集群故障、安全事件与 PromQL 规则由后续评估器补齐。</p>
 */
public class ThresholdEvaluator {

    private static final Logger LOG = LoggerFactory.getLogger(ThresholdEvaluator.class);
    private static final AtomicLong EVENT_SEQ = new AtomicLong();

    private static final class State {
        long aboveSince;
        boolean firing;
        AlertRule rule;
    }

    private record Sample(String instance, double value) {
    }

    private final RuleStore rules;
    private final NodeRegistry nodes;
    private final VmQueryClient vm;
    private final AlertEventStore events;
    private final LongSupplier clock;
    private final Map<String, State> states = new HashMap<>();

    public ThresholdEvaluator(RuleStore rules, NodeRegistry nodes, VmQueryClient vm,
                              AlertEventStore events, LongSupplier clock) {
        this.rules = rules;
        this.nodes = nodes;
        this.vm = vm;
        this.events = events;
        this.clock = clock;
    }

    /** 执行一轮评估，返回本轮产生的事件数（触发 + 恢复）。 */
    public synchronized int evaluateOnce() {
        long now = clock.getAsLong();
        List<AlertRule> all = rules.list();
        Set<String> active = new HashSet<>();
        int emitted = 0;

        for (AlertRule rule : all) {
            if (!rule.enabled() || !isThreshold(rule)) {
                continue;
            }
            if (rule.silenced()) {
                if (rule.silenceUntil() == null || rule.silenceUntil() == 0 || now < rule.silenceUntil()) {
                    continue;
                }
                // 到期自动解除静默
                rule = rule.withSilence(false, null);
                try {
                    rules.update(rule);
                } catch (RuntimeException e) {
                    LOG.warn("自动解除规则静默失败: {}", rule.id(), e);
                }
            }
            if (inQuietPeriod(rule.quietPeriods(), now)) {
                continue;
            }
            active.add(rule.id());

            for (Node node : nodes.listHostNodes()) {
                if (!matchesGroup(rule.group(), node.group) || !matchesScope(rule, node.hostname)) {
                    continue;
                }
                for (Sample sample : latestSamples(node.hostname, rule.metric())) {
                    String key = rule.id() + "|" + node.hostname + "|" + sample.instance();
                    State state = states.computeIfAbsent(key, k -> new State());
                    state.rule = rule;
                    boolean cond = compare(rule.operator(), sample.value(), rule.threshold());
                    if (cond) {
                        if (state.aboveSince == 0) {
                            state.aboveSince = now;
                        }
                        if (!state.firing && now - state.aboveSince >= parseForMillis(rule.forDuration())) {
                            state.firing = true;
                            events.add(fireEvent(rule, node, sample, now));
                            emitted++;
                        }
                    } else {
                        if (state.firing) {
                            state.firing = false;
                            events.add(resolveEvent(rule, node, sample.instance(), sample.value(), now,
                                    "节点 " + node.hostname + " 指标 " + conditionMetric(rule)
                                            + " 已恢复（规则：" + rule.name() + "）"));
                            emitted++;
                        }
                        state.aboveSince = 0;
                    }
                }
            }
        }

        emitted += closeInactiveRules(active, now);
        return emitted;
    }

    /**
     * 关闭已停用或已删除规则遗留的 firing 状态，避免规则生命周期结束后告警永久残留。
     */
    private int closeInactiveRules(Set<String> active, long now) {
        int emitted = 0;
        Iterator<Map.Entry<String, State>> it = states.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, State> entry = it.next();
            String key = entry.getKey();
            State state = entry.getValue();
            String ruleId = key.split("\\|", 2)[0];
            if (!active.contains(ruleId)) {
                if (state.firing) {
                    String[] parts = key.split("\\|", 3);
                    String node = parts.length > 1 ? parts[1] : "";
                    String instance = parts.length > 2 ? parts[2] : "";
                    events.add(AlertEvent.builder()
                            .id(genEventId())
                            .ruleId(ruleId)
                            .ruleName(state.rule == null ? "" : state.rule.name())
                            .node(node)
                            .instance(instance)
                            .state(AlertEvent.STATE_RESOLVED)
                            .message("规则已停用或删除，告警状态已关闭")
                            .endsAt(now)
                            .build());
                    emitted++;
                }
                it.remove();
            }
        }
        return emitted;
    }

    private AlertEvent fireEvent(AlertRule rule, Node node, Sample sample, long now) {
        return AlertEvent.builder()
                .id(genEventId())
                .ruleId(rule.id())
                .ruleName(rule.name())
                .ruleType(rule.type() == null || rule.type().isEmpty() ? null : rule.type())
                .node(node.hostname)
                .nodeIp(node.ip)
                .instance(sample.instance())
                .metric(conditionMetric(rule))
                .value(sample.value())
                .operator(rule.operator())
                .threshold(rule.threshold())
                .severity(rule.severity())
                .state(AlertEvent.STATE_FIRING)
                .message(triggerMessage(rule, node.hostname, sample.value()))
                .startsAt(now)
                .notify(rule.notifyChannels())
                .build();
    }

    private AlertEvent resolveEvent(AlertRule rule, Node node, String instance, double value,
                                    long now, String message) {
        return AlertEvent.builder()
                .id(genEventId())
                .ruleId(rule.id())
                .ruleName(rule.name())
                .ruleType(rule.type() == null || rule.type().isEmpty() ? null : rule.type())
                .node(node.hostname)
                .nodeIp(node.ip)
                .instance(instance)
                .metric(conditionMetric(rule))
                .value(value)
                .operator(rule.operator())
                .threshold(rule.threshold())
                .severity(rule.severity())
                .state(AlertEvent.STATE_RESOLVED)
                .message(message)
                .endsAt(now)
                .notify(rule.notifyChannels())
                .build();
    }

    private List<Sample> latestSamples(String node, String metric) {
        List<Series> series;
        try {
            series = vm.queryInstant(node, metric, Map.of());
        } catch (RuntimeException e) {
            LOG.warn("评估查询指标失败: node={}, metric={}", node, metric, e);
            return List.of();
        }
        List<Sample> out = new ArrayList<>(series.size());
        for (Series s : series) {
            Point latest = null;
            if (s.points() != null) {
                for (Point p : s.points()) {
                    if (latest == null || p.timestamp() > latest.timestamp()) {
                        latest = p;
                    }
                }
            }
            if (latest == null) {
                continue;
            }
            String instance = s.labels() == null ? "" : s.labels().getOrDefault("instance", "");
            out.add(new Sample(instance, latest.value()));
        }
        return out;
    }

    private static boolean isThreshold(AlertRule rule) {
        String type = rule.type();
        return type == null || type.isEmpty() || "threshold".equals(type);
    }

    private static boolean matchesGroup(String ruleGroup, String nodeGroup) {
        return ruleGroup == null || ruleGroup.isEmpty() || ruleGroup.equals(nodeGroup);
    }

    private static boolean matchesScope(AlertRule rule, String node) {
        if (!"specified".equals(rule.scope())) {
            return true;
        }
        return rule.nodes() != null && rule.nodes().contains(node);
    }

    static boolean compare(String op, double left, double right) {
        return switch (op) {
            case ">" -> left > right;
            case ">=" -> left >= right;
            case "<" -> left < right;
            case "<=" -> left <= right;
            case "==" -> left == right;
            case "!=" -> left != right;
            default -> false;
        };
    }

    static String conditionMetric(AlertRule rule) {
        return "promql".equals(rule.type()) ? rule.expr() : rule.metric();
    }

    static String triggerMessage(AlertRule rule, String node, double value) {
        return "节点 " + node + " 指标 " + conditionMetric(rule) + " = " + formatFloat(value)
                + " " + rule.operator() + " 阈值 " + formatFloat(rule.threshold())
                + "（规则：" + rule.name() + "）";
    }

    static String formatFloat(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /** "5m" 之类解析为毫秒；空/0 表示立即触发，非法值视为永不触发（避免误报风暴）。 */
    static long parseForMillis(String value) {
        if (value == null || value.isEmpty() || value.equals("0") || value.equals("0s")) {
            return 0;
        }
        double millis = 0;
        int i = 0;
        boolean any = false;
        while (i < value.length()) {
            int start = i;
            while (i < value.length() && (Character.isDigit(value.charAt(i)) || value.charAt(i) == '.')) {
                i++;
            }
            if (i == start) {
                return Long.MAX_VALUE / 4;
            }
            double amount;
            try {
                amount = Double.parseDouble(value.substring(start, i));
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE / 4;
            }
            int unitStart = i;
            while (i < value.length() && Character.isLetter(value.charAt(i))) {
                i++;
            }
            String unit = value.substring(unitStart, i);
            millis += switch (unit) {
                case "ns" -> amount / 1_000_000;
                case "us", "µs" -> amount / 1_000;
                case "ms" -> amount;
                case "s" -> amount * 1_000;
                case "m" -> amount * 60_000;
                case "h" -> amount * 3_600_000;
                default -> Long.MAX_VALUE / 4;
            };
            any = true;
        }
        return any ? (long) millis : Long.MAX_VALUE / 4;
    }

    static boolean inQuietPeriod(List<QuietPeriod> periods, long nowMillis) {
        if (periods == null || periods.isEmpty()) {
            return false;
        }
        LocalDateTime t = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneId.systemDefault());
        int weekday = t.getDayOfWeek().getValue() % 7; // 0=周日 .. 6=周六
        int nowMin = t.getHour() * 60 + t.getMinute();
        for (QuietPeriod p : periods) {
            if (p == null || p.days() != null && !p.days().isEmpty() && !p.days().contains(weekday)) {
                continue;
            }
            int start = parseHHMM(p.start());
            int end = parseHHMM(p.end());
            if (start < 0 || end < 0) {
                continue;
            }
            if (start <= end) {
                if (nowMin >= start && nowMin < end) {
                    return true;
                }
            } else if (nowMin >= start || nowMin < end) {
                return true;
            }
        }
        return false;
    }

    private static int parseHHMM(String value) {
        if (value == null || value.length() != 5 || value.charAt(2) != ':') {
            return -1;
        }
        for (int i : new int[]{0, 1, 3, 4}) {
            if (!Character.isDigit(value.charAt(i))) {
                return -1;
            }
        }
        int h = Integer.parseInt(value.substring(0, 2));
        int m = Integer.parseInt(value.substring(3, 5));
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            return -1;
        }
        return h * 60 + m;
    }

    static String genEventId() {
        return "e-" + Long.toString(System.nanoTime(), 36) + "-"
                + Long.toString(EVENT_SEQ.incrementAndGet(), 36);
    }
}
