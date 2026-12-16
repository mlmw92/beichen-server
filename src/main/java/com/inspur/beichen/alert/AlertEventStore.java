package com.inspur.beichen.alert;

import com.inspur.beichen.ingest.Metric;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 告警事件存储：写入时序库 {@code monitor_alert}，读取时对同一
 * (rule, host, instance) 只保留最新状态，避免 firing/resolved 展示成两行。
 *
 * <p>与 Go 版一致，事件标签里 node 固定为 {@code system}，被监控节点放在
 * {@code host} 标签，避免与指标写入的 node 标签冲突。</p>
 */
public class AlertEventStore {

    private static final Logger LOG = LoggerFactory.getLogger(AlertEventStore.class);

    /** 告警事件在时序库中的指标名。 */
    public static final String METRIC = "monitor_alert";
    /** 查询历史事件时向时序库回看的窗口（720 小时 = 30 天）。 */
    private static final Duration LOOKBACK = Duration.ofHours(720);

    /** 时序库写入客户端。 */
    private final RemoteWriteClient writer;
    /** 时序库查询客户端。 */
    private final VmQueryClient vm;

    /**
     * 构造事件存储。
     *
     * @param writer 时序库写入客户端
     * @param vm     时序库查询客户端
     */
    public AlertEventStore(RemoteWriteClient writer, VmQueryClient vm) {
        this.writer = writer;
        this.vm = vm;
    }

    /** 写入一条告警事件（仅在状态切换时调用，避免刷屏）。 */
    public void add(AlertEvent e) {
        Metric m = new Metric();
        m.node = "system";
        m.name = METRIC;
        m.labels = labels(e);
        m.value = e.value();
        m.timestamp = e.startsAt() != 0 ? e.startsAt() : e.endsAt();
        try {
            writer.write(List.of(m));
        } catch (RuntimeException ex) {
            LOG.error("告警事件写入时序库失败: rule={}, node={}", e.ruleName(), e.node(), ex);
        }
    }

    /** 把事件转换为时序库标签集合；message 中的换行会被压成空格。 */
    static Map<String, String> labels(AlertEvent e) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("rule", e.ruleId());
        labels.put("name", e.ruleName());
        labels.put("host", e.node());
        labels.put("instance", e.instance());
        labels.put("severity", e.severity());
        labels.put("state", e.state());
        if (e.isSuppressed()) {
            labels.put("suppressed", "true");
        }
        if (e.groupKey() != null && !e.groupKey().isEmpty()) {
            labels.put("group", e.groupKey());
        }
        if (!e.metric().isEmpty()) {
            labels.put("metric", e.metric());
        }
        if (e.ruleType() != null && !e.ruleType().isEmpty()) {
            labels.put("ruleType", e.ruleType());
        }
        if (!e.operator().isEmpty()) {
            labels.put("operator", e.operator());
        }
        labels.put("threshold", formatNumber(e.threshold()));
        if (!e.message().isEmpty()) {
            labels.put("message", e.message().replace("\n", " "));
        }
        if (e.isTest()) {
            labels.put("test", "true");
        }
        return labels;
    }

    /** 阈值格式化：整数值去掉小数点，非整数保留原样。 */
    private static String formatNumber(double v) {
        if (v == Math.rint(v) && !Double.isInfinite(v)) {
            return String.valueOf((long) v);
        }
        return String.valueOf(v);
    }

    /** 最近 limit 条事件，按事件时间倒序。 */
    public List<AlertEvent> recent(int limit) {
        List<AlertEvent> latest = latestPerKey(load());
        latest.sort(Comparator.comparingLong(AlertEvent::eventTime).reversed());
        return latest.size() > limit ? new ArrayList<>(latest.subList(0, limit)) : latest;
    }

    /** 当前活跃（firing）事件；同一 (rule, node, instance) 只保留最新状态。 */
    public List<AlertEvent> active() {
        try {
            return activeWithError();
        } catch (RuntimeException e) {
            LOG.warn("告警事件查询失败", e);
            return List.of();
        }
    }

    /**
     * 当前活跃（firing）事件，查询失败时抛出异常。
     * 供值班台等需要把「查询失败」与「0 条告警」区分开的调用方使用。
     */
    public List<AlertEvent> activeWithError() {
        List<AlertEvent> out = new ArrayList<>();
        for (AlertEvent ev : latestPerKey(vm.queryLookback("system", METRIC, Map.of(), LOOKBACK))) {
            if (!ev.isTest() && AlertEvent.STATE_FIRING.equals(ev.state())) {
                out.add(ev);
            }
        }
        out.sort(Comparator.comparingLong(AlertEvent::eventTime).reversed());
        return out;
    }

    /** 查询回看窗口内的全部事件序列；查询失败记录告警并返回空列表。 */
    private List<Series> load() {
        try {
            return vm.queryLookback("system", METRIC, Map.of(), LOOKBACK);
        } catch (RuntimeException e) {
            LOG.warn("告警事件查询失败", e);
            return List.of();
        }
    }

    /**
     * 对同一 rule|node|instance 只保留最新一条事件：
     * 时间更晚者胜出；时间相同则 suppressed 优先，保证抑制状态可见。
     */
    private static List<AlertEvent> latestPerKey(List<Series> series) {
        Map<String, AlertEvent> latest = new LinkedHashMap<>();
        Set<String> order = new LinkedHashSet<>();
        for (Series s : series) {
            Point p = latestPoint(s);
            if (p == null) {
                continue;
            }
            AlertEvent ev = fromSeries(s.labels(), p);
            String key = ev.ruleId() + "|" + ev.node() + "|" + ev.instance();
            AlertEvent cur = latest.get(key);
            if (cur == null) {
                order.add(key);
                latest.put(key, ev);
                continue;
            }
            if (ev.eventTime() > cur.eventTime()
                    || (ev.eventTime() == cur.eventTime() && ev.isSuppressed() && !cur.isSuppressed())) {
                latest.put(key, ev);
            }
        }
        List<AlertEvent> out = new ArrayList<>(latest.size());
        for (String key : order) {
            out.add(latest.get(key));
        }
        return out;
    }

    /** 取序列中时间戳最大的点，序列无点时返回 null。 */
    private static Point latestPoint(Series s) {
        Point best = null;
        if (s.points() == null) {
            return null;
        }
        for (Point p : s.points()) {
            if (best == null || p.timestamp() > best.timestamp()) {
                best = p;
            }
        }
        return best;
    }

    /** 从 VM 序列标签与点构造事件。ID 不落库，保持为空。 */
    static AlertEvent fromSeries(Map<String, String> labels, Point p) {
        String state = AlertEvent.STATE_RESOLVED.equals(labels.get("state"))
                ? AlertEvent.STATE_RESOLVED : AlertEvent.STATE_FIRING;
        AlertEvent.Builder b = AlertEvent.builder()
                .ruleId(labels.get("rule"))
                .ruleName(labels.get("name"))
                .node(labels.get("host"))
                .instance(labels.get("instance"))
                .severity(labels.get("severity"))
                .state(state)
                .value(p.value());
        if (labels.get("ruleType") != null) {
            b.ruleType(labels.get("ruleType"));
        }
        if (labels.get("metric") != null) {
            b.metric(labels.get("metric"));
        }
        if (labels.get("operator") != null) {
            b.operator(labels.get("operator"));
        }
        if (labels.get("threshold") != null) {
            try {
                b.threshold(Double.parseDouble(labels.get("threshold")));
            } catch (NumberFormatException ignored) {
                // 阈值标签损坏时按 0 处理，事件其余字段仍可用。
            }
        }
        if (labels.get("message") != null) {
            b.message(labels.get("message"));
        }
        if ("true".equals(labels.get("suppressed"))) {
            b.suppressed(true);
        }
        if ("true".equals(labels.get("test"))) {
            b.test(true);
        }
        if (labels.get("group") != null) {
            b.groupKey(labels.get("group"));
        }
        if (state.equals(AlertEvent.STATE_RESOLVED)) {
            b.endsAt(p.timestamp());
        } else {
            b.startsAt(p.timestamp());
        }
        return b.build();
    }
}
