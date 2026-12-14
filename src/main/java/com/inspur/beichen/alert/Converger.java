package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警收敛：把一批同组告警合并为「头部告警 + 摘要」。
 *
 * <p>语义与 Go 版 {@code convergeEvents} 一致：0/1 条原样返回；≥2 条取级别最高、
 * 同级最早触发的一条作为头部，其余折叠为规则/范围/级别统计与 Top N 明细。
 * 摘要以追加方式写入头部描述，因此必须在渠道模板渲染之后执行，否则模板会覆盖摘要。</p>
 */
final class Converger {

    private Converger() {
    }

    static List<AlertEvent> converge(List<AlertEvent> events, int headCount, List<String> notes) {
        if (events == null || events.size() <= 1) {
            return events == null ? List.of() : events;
        }
        int limit = headCount <= 0 ? 5 : Math.min(headCount, 20);

        List<AlertEvent> ordered = new ArrayList<>(events);
        ordered.sort(Comparator
                .comparingInt((AlertEvent e) -> severityRank(e.severity()))
                .thenComparingLong(AlertEvent::startsAt)
                .thenComparing(e -> e.node() == null ? "" : e.node()));

        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        Map<String, Boolean> nodes = new LinkedHashMap<>();
        List<String> rules = new ArrayList<>();
        for (AlertEvent e : ordered) {
            bySeverity.merge(e.severity() == null ? "" : e.severity(), 1, Integer::sum);
            if (e.node() != null && !e.node().isEmpty()) {
                nodes.put(e.node(), Boolean.TRUE);
            }
            if (e.ruleName() != null && !e.ruleName().isEmpty() && !rules.contains(e.ruleName())) {
                rules.add(e.ruleName());
            }
        }
        rules.sort(String::compareTo);
        int top = Math.min(limit, ordered.size());

        AlertEvent head = ordered.get(0);
        StringBuilder b = new StringBuilder();
        b.append(head.message() == null ? "" : head.message());
        b.append("\n\n【告警收敛】共 ").append(ordered.size()).append(" 条告警合并为 1 条");
        if (!rules.isEmpty()) {
            b.append("\n  规则：").append(rulesBrief(rules)).append("（共 ").append(rules.size()).append(" 类）");
        }
        b.append("\n  范围：").append(nodes.size()).append(" 台主机");
        b.append("\n  级别：").append(severityBrief(bySeverity));
        b.append("\n  最高：").append(head.severity() == null ? "" : head.severity());
        b.append("\nTop ").append(top).append("：");
        for (int i = 0; i < top; i++) {
            b.append("\n  ").append(i + 1).append(". ").append(eventBrief(ordered.get(i)));
        }
        int rest = ordered.size() - top;
        if (rest > 0) {
            b.append("\n其余 ").append(rest).append(" 条已折叠（可在告警中心查看完整列表）。");
        }
        if (notes != null && !notes.isEmpty()) {
            b.append("\n关联结论：");
            for (String note : notes) {
                b.append("\n  - ").append(note);
            }
        }
        return List.of(head.toBuilder().message(b.toString()).build());
    }

    private static int severityRank(String severity) {
        return switch (severity == null ? "" : severity) {
            case "critical" -> 0;
            case "warning" -> 1;
            case "info" -> 2;
            default -> 3;
        };
    }

    private static String rulesBrief(List<String> names) {
        if (names.size() <= 3) {
            return String.join("、", names);
        }
        return String.join("、", names.subList(0, 3)) + " 等";
    }

    private static String severityBrief(Map<String, Integer> counts) {
        List<String> parts = new ArrayList<>();
        for (String s : List.of("critical", "warning", "info")) {
            Integer n = counts.remove(s);
            if (n != null && n > 0) {
                parts.add(s + " " + n);
            }
        }
        List<String> rest = new ArrayList<>(counts.keySet());
        rest.sort(String::compareTo);
        for (String s : rest) {
            parts.add(s + " " + counts.get(s));
        }
        return String.join(" / ", parts);
    }

    private static String eventBrief(AlertEvent e) {
        StringBuilder b = new StringBuilder("[").append(e.severity() == null ? "" : e.severity()).append("] ");
        if (e.node() != null && !e.node().isEmpty()) {
            b.append(e.node()).append(' ');
        }
        if (e.instance() != null && !e.instance().isEmpty() && !e.instance().equals(e.node())) {
            b.append(e.instance()).append(' ');
        }
        if (e.metric() != null) {
            b.append(e.metric());
        }
        if (e.operator() != null && !e.operator().isEmpty()) {
            b.append(' ').append(number(e.value())).append(' ').append(e.operator())
                    .append(' ').append(number(e.threshold()));
        }
        return b.toString().stripTrailing();
    }

    /** 最短可读数值：92.40 → "92.4"，90.00 → "90"。 */
    private static String number(double value) {
        if (value == Math.rint(value)) {
            return String.valueOf((long) value);
        }
        return String.valueOf(Math.round(value * 100) / 100.0);
    }
}
