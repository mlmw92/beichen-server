package com.inspur.beichen.ai;

import com.inspur.beichen.alert.AlertEvent;
import com.inspur.beichen.alert.AlertEventStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.dial.DialResult;
import com.inspur.beichen.dial.DialTask;
import com.inspur.beichen.dial.DialTaskStore;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * AI 上下文摘要构建器：把当前可见节点、活跃告警与拨测异常压缩成简短中文文本，
 * 作为系统提示词的一部分发给模型；按调用者资源范围过滤，不发送日志正文与资产敏感属性。
 */
public class AiContextBuilder {

    /** 最多列出的离线主机数。 */
    private static final int MAX_OFFLINE_HOSTS = 10;
    /** 最多列出的告警条数。 */
    private static final int MAX_ALERTS = 8;
    /** 最多列出的拨测异常数。 */
    private static final int MAX_DIAL_FAILURES = 8;
    /** 时间展示格式。 */
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 告警事件存储。 */
    private final AlertEventStore alerts;
    /** 拨测任务存储。 */
    private final DialTaskStore dialTasks;

    /** 注入节点、告警与拨测存储。 */
    public AiContextBuilder(NodeRegistry nodes, AlertEventStore alerts, DialTaskStore dialTasks) {
        this.nodes = nodes;
        this.alerts = alerts;
        this.dialTasks = dialTasks;
    }

    /** 构建当前时刻的实时监控摘要文本。 */
    public String build(AuthPrincipal principal) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前时间：").append(TIME_FMT.format(Instant.now())).append('\n');
        appendNodes(sb, principal);
        appendAlerts(sb, principal);
        appendDial(sb);
        return sb.toString();
    }

    /** 追加节点在线概况与离线主机列表（按资源范围过滤）。 */
    private void appendNodes(StringBuilder sb, AuthPrincipal principal) {
        List<Node> list = new ArrayList<>();
        for (Node n : nodes.listHostNodes()) {
            if (visibleNode(principal, n)) {
                list.add(n);
            }
        }
        int online = 0;
        List<String> offline = new ArrayList<>();
        for (Node n : list) {
            if ("online".equals(n.status)) {
                online++;
            } else {
                offline.add(n.hostname);
            }
        }
        sb.append("主机共 ").append(list.size()).append(" 台，在线 ").append(online)
                .append("，离线 ").append(offline.size()).append('\n');
        if (!offline.isEmpty()) {
            sb.append("离线主机：").append(String.join("、", limit(offline, MAX_OFFLINE_HOSTS)));
            if (offline.size() > MAX_OFFLINE_HOSTS) {
                sb.append(" 等 ").append(offline.size()).append(" 台");
            }
            sb.append('\n');
        }
    }

    /** 追加活跃告警概况与按级别排序的前若干条明细。 */
    private void appendAlerts(StringBuilder sb, AuthPrincipal principal) {
        List<AlertEvent> active = new ArrayList<>();
        List<AlertEvent> all = alerts == null ? List.of() : alerts.active();
        for (AlertEvent e : all) {
            if (e == null || !visibleAlert(principal, e.node())) {
                continue;
            }
            active.add(e);
        }
        int critical = 0;
        int warning = 0;
        int info = 0;
        for (AlertEvent e : active) {
            String sev = e.severity() == null ? "" : e.severity().toLowerCase();
            switch (sev) {
                case "critical" -> critical++;
                case "warning" -> warning++;
                default -> info++;
            }
        }
        sb.append("活跃告警 ").append(active.size()).append(" 条（critical ").append(critical)
                .append(" / warning ").append(warning).append(" / info ").append(info).append("）\n");
        active.sort(Comparator.comparingInt((AlertEvent e) -> severityRank(e.severity()))
                .thenComparing(Comparator.comparingLong(AlertEvent::startsAt).reversed()));
        for (AlertEvent e : active.subList(0, Math.min(active.size(), MAX_ALERTS))) {
            sb.append("- [").append(e.severity()).append("] ").append(e.ruleName())
                    .append(" @ ").append(e.node());
            if (e.instance() != null && !e.instance().isBlank()) {
                sb.append("（").append(e.instance()).append("）");
            }
            if (e.message() != null && !e.message().isBlank()) {
                sb.append("：").append(e.message().replaceAll("\\s+", " ").trim());
            }
            sb.append('\n');
        }
        if (active.size() > MAX_ALERTS) {
            sb.append("（其余 ").append(active.size() - MAX_ALERTS).append(" 条告警未列出）\n");
        }
    }

    /** 追加拨测任务概况与失败任务明细。 */
    private void appendDial(StringBuilder sb) {
        if (dialTasks == null) {
            return;
        }
        List<DialTask> tasks = new ArrayList<>();
        for (DialTask t : dialTasks.list()) {
            if (t != null && t.enabled()) {
                tasks.add(t);
            }
        }
        Map<String, DialResult> last = dialTasks.lastResults();
        List<String> down = new ArrayList<>();
        for (DialTask t : tasks) {
            DialResult r = last.get(t.id());
            if (r != null && !r.up()) {
                String reason = r.error() == null || r.error().isBlank() ? "未知原因" : r.error();
                down.add(t.name() + "：" + reason + "（延迟 " + r.latency() + "ms）");
            }
        }
        sb.append("拨测任务 ").append(tasks.size()).append(" 个，异常 ").append(down.size()).append(" 个\n");
        if (!down.isEmpty()) {
            for (String item : limit(down, MAX_DIAL_FAILURES)) {
                sb.append("- ").append(item).append('\n');
            }
            if (down.size() > MAX_DIAL_FAILURES) {
                sb.append("（其余 ").append(down.size() - MAX_DIAL_FAILURES).append(" 个异常任务未列出）\n");
            }
        }
    }

    /** 判断节点是否在调用者可见范围内。 */
    private static boolean visibleNode(AuthPrincipal p, Node n) {
        return p == null || p.isGlobal() || p.canAccessGroup(n.group);
    }

    /** 判断告警所属节点是否在调用者可见范围内。 */
    private boolean visibleAlert(AuthPrincipal p, String hostname) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        String group = nodes.get(hostname).map(n -> n.group).orElse("");
        return p.canAccessGroup(group);
    }

    /** 告警级别排序权重：critical 最优先。 */
    private static int severityRank(String severity) {
        if ("critical".equalsIgnoreCase(severity)) return 0;
        if ("warning".equalsIgnoreCase(severity)) return 1;
        return 2;
    }

    /** 截取列表前 max 项。 */
    private static List<String> limit(List<String> list, int max) {
        return list.size() <= max ? list : new ArrayList<>(list.subList(0, max));
    }
}
