package com.inspur.beichen.alert;

import com.inspur.beichen.host.MiddlewareTypes;
import com.inspur.beichen.ingest.ReportPayload;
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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 告警评估：每轮遍历启用规则，按类型分派到对应评估逻辑，条件持续 for 时长后触发，
 * 条件消失后恢复。
 *
 * <p>已覆盖传统阈值规则（type 为空或 threshold）、主机离线（node_offline）、
 * 服务离线（service_down）、主从切换（role_change）、集群故障（cluster_fault）、
 * 安全事件（security_event，由上报队列驱动）与 PromQL 规则。</p>
 */
public class AlertEvaluator {

    private static final Logger LOG = LoggerFactory.getLogger(AlertEvaluator.class);
    /** 事件 ID 自增序号，与纳秒时间戳组合保证进程内唯一。 */
    private static final AtomicLong EVENT_SEQ = new AtomicLong();
    /** 消息中时间戳的展示格式。 */
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 单轮 PromQL 规则最多评估的序列数，防止一条宽表达式拖垮整轮评估。 */
    static final int MAX_PROMQL_SERIES = 200;
    /** 存活指标的样本新鲜窗口（约 6 个采集周期）；窗口外的陈旧样本不参与判定。 */
    static final long FRESH_SAMPLE_WINDOW_MS = 90_000;

    /** 单个告警实例（规则 × 节点 × 实例）的评估状态。 */
    private static final class State {
        /** 条件首次满足的时间戳（0 表示当前不满足）。 */
        long aboveSince;
        /** 是否处于 firing 状态。 */
        boolean firing;
        /** 首次触发时间，用于升级计时。 */
        long firedAt;
        /** 是否已执行过升级通知。 */
        boolean escalated;
        /** 上次升级/重复提醒时间。 */
        long lastRepeat;
        /** 最近一次评估使用的规则（规则停用时用于生成恢复事件）。 */
        AlertRule rule;
        /** 主从切换规则：上次评估记录的 role 标签。 */
        String lastRole;
    }

    /** 某节点某指标的实例样本。 */
    private record Sample(String instance, double value) {
    }

    /** 中间件实例的角色样本。 */
    private record RoleSample(String instance, String role, String group, String topology,
                              double value) {
    }

    /**
     * MySQL GR 元数据。
     *
     * @param modes  实例 -> 是否单主模式
     * @param views  实例 -> 组视图成员列表
     * @param states 实例 -> (成员 -> 状态文本)
     */
    private record GrMeta(Map<String, Boolean> modes, Map<String, List<String>> views,
                          Map<String, Map<String, String>> states) {
    }

    /** 规则存储。 */
    private final RuleStore rules;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 告警事件存储。 */
    private final AlertEventStore events;
    /** 时钟源。 */
    private final LongSupplier clock;
    /** 各告警实例的评估状态表，键 ruleId|node|instance。 */
    private final Map<String, State> states = new HashMap<>();
    /** 安全事件去重：rule|node|eventId 已按该规则处理过。 */
    private final Map<String, Long> securityRuleEvents = new HashMap<>();
    /** 安全事件上报队列（可选）。 */
    private SecurityEventQueue securityEvents;
    /** 维护窗口存储（可选）。 */
    private MaintenanceStore maintenance;
    /** 抑制规则存储（可选）。 */
    private InhibitStore inhibit;
    /** 分组配置存储（可选）。 */
    private GroupingStore grouping;
    /** 当前分组器；未启用分组时为 null。 */
    private Grouper grouper;
    /** 上次构建分组器时的配置快照，用于判断配置是否变化。 */
    private GroupingConfig lastGroupingConfig;
    /** 分组批次通知监听器；装配时指向通知派发器。 */
    private Consumer<List<AlertEvent>> groupListener = events -> {
    };
    /** 本轮产生的事件，评估结束后统一计算抑制并落库/通知。 */
    private final List<AlertEvent> pending = new ArrayList<>();
    /** 活跃 firing 事件，供抑制判定使用。 */
    private final Map<String, FiringEntry> firing = new LinkedHashMap<>();
    /** 事件通知监听器；默认空实现，装配时指向通知派发器。 */
    private Consumer<AlertEvent> eventListener = event -> {
    };
    /** 每轮评估完成后的观察回调（自监控计数用）；默认空实现。 */
    private volatile Runnable evalObserver = () -> {
    };

    /** 注入评估完成观察回调（如自监控 AddEval）。 */
    public void setEvalObserver(Runnable observer) {
        this.evalObserver = observer == null ? () -> {
        } : observer;
    }

    /** 返回当前活跃告警计数：[firing 总数, 其中被抑制数]（供自监控拉取）。 */
    public synchronized int[] activeCounts() {
        int suppressed = 0;
        for (FiringEntry entry : firing.values()) {
            if (entry.suppressed) {
                suppressed++;
            }
        }
        return new int[]{firing.size(), suppressed};
    }

    /** 活跃 firing 事件的索引项。 */
    private static final class FiringEntry {
        /** 当前事件（可能被抑制状态改写）。 */
        AlertEvent event;
        /** 是否被抑制规则抑制。 */
        boolean suppressed;
        /** 抑制来源说明。 */
        String suppressedBy;

        FiringEntry(AlertEvent event) {
            this.event = event;
        }
    }

    /**
     * 构造评估器并从持久化事件恢复活跃状态。
     *
     * @param rules  规则存储
     * @param nodes  节点注册表
     * @param vm     时序库查询客户端
     * @param events 事件存储，可为 null
     * @param clock  时钟源
     */
    public AlertEvaluator(RuleStore rules, NodeRegistry nodes, VmQueryClient vm,
                              AlertEventStore events, LongSupplier clock) {
        this.rules = rules;
        this.nodes = nodes;
        this.vm = vm;
        this.events = events;
        this.clock = clock;
        restoreActiveState();
    }

    /**
     * 从持久化告警事件恢复进程重启前的 firing 状态：统一 firing 索引保留抑制关系，
     * 普通规则回填 states 的持续计时（以原 startsAt 为准），避免重启后重复通知。
     * 拨测/证书事件由 {@link DialAlertBridge} 恢复各自状态，这里只进入统一 firing 索引。
     */
    private void restoreActiveState() {
        if (events == null) {
            return;
        }
        List<AlertEvent> active;
        try {
            active = events.active();
        } catch (RuntimeException e) {
            LOG.warn("恢复活跃告警状态失败", e);
            return;
        }
        for (AlertEvent ev : active) {
            if (ev == null) {
                continue;
            }
            String key = firingKey(ev);
            FiringEntry entry = new FiringEntry(ev);
            entry.suppressed = ev.isSuppressed();
            firing.put(key, entry);
            String ruleId = ev.ruleId() == null ? "" : ev.ruleId();
            if (ruleId.startsWith("dialtest-") || ruleId.startsWith("dialcert-")) {
                continue;
            }
            State st = new State();
            st.aboveSince = ev.startsAt();
            st.firing = true;
            st.firedAt = ev.startsAt();
            states.put(key, st);
        }
    }

    /** 注入安全事件队列；未注入时安全事件规则不参与评估。 */
    public void setSecurityEvents(SecurityEventQueue securityEvents) {
        this.securityEvents = securityEvents;
    }

    /** 注入维护窗口；窗口内告警记录但跳过外部通知。 */
    public void setMaintenanceStore(MaintenanceStore maintenance) {
        this.maintenance = maintenance;
    }

    /** 注入抑制规则存储；源告警 firing 时抑制匹配的告警通知。 */
    public void setInhibitStore(InhibitStore inhibit) {
        this.inhibit = inhibit;
    }

    /** 注入事件通知监听器；在事件写入存储之后调用，异常由监听器自行处理。 */
    public void setEventListener(Consumer<AlertEvent> eventListener) {
        this.eventListener = eventListener == null ? event -> {
        } : eventListener;
    }

    /** 注入分组配置；保存配置后下一轮评估即按新维度聚合。 */
    public void setGroupingStore(GroupingStore grouping) {
        this.grouping = grouping;
        this.lastGroupingConfig = null;
    }

    /** 注入分组批次通知监听器；未注入时分组通知静默丢弃。 */
    public void setGroupListener(Consumer<List<AlertEvent>> groupListener) {
        this.groupListener = groupListener == null ? events -> {
        } : groupListener;
    }

    /** 按当前配置创建/重建分组器；未启用分组时逐条通知。 */
    private void configureGrouping() {
        if (grouping == null) {
            grouper = null;
            lastGroupingConfig = null;
            return;
        }
        GroupingConfig cfg = grouping.get();
        if (cfg == lastGroupingConfig) {
            return;
        }
        lastGroupingConfig = cfg;
        if (!cfg.enabled()) {
            grouper = null;
            return;
        }
        long wait = GroupingStore.parseDuration(cfg.groupWait());
        long interval = GroupingStore.parseDuration(cfg.groupInterval());
        long window = GroupingStore.parseDuration(cfg.convergeWindow());
        grouper = new Grouper(cfg.groupBy(), wait, interval, this::dispatchGroup);
        grouper.setConverge(cfg.convergeEnabled(), cfg.convergeBy(), window);
    }

    /** 抑制与维护窗口内的事件不进入分组通知。 */
    private void dispatchGroup(List<AlertEvent> events) {
        if (maintenance != null && maintenance.isActive(clock.getAsLong())) {
            return;
        }
        List<AlertEvent> sendable = events.stream().filter(e -> !e.isSuppressed()).toList();
        if (sendable.isEmpty()) {
            return;
        }
        try {
            groupListener.accept(sendable);
        } catch (RuntimeException e) {
            LOG.warn("分组通知派发失败: count={}", sendable.size(), e);
        }
    }

    /** 事件唯一出口：本轮先收集，评估结束后统一计算抑制、落库并通知。 */
    private void emit(AlertEvent event) {
        pending.add(event);
    }

    /**
     * 统一处理本轮事件：先更新活跃 firing 表，再计算抑制，最后落库并通知。
     * 源告警恢复后，曾被抑制的目标告警会重新计算并补发通知。
     */
    private void flushEvents(long now) {
        if (pending.isEmpty() && (inhibit == null || inhibit.list().isEmpty())) {
            return;
        }
        Set<String> previouslySuppressed = new HashSet<>();
        for (Map.Entry<String, FiringEntry> e : firing.entrySet()) {
            if (e.getValue().suppressed) {
                previouslySuppressed.add(e.getKey());
            }
        }
        for (AlertEvent event : pending) {
            String key = firingKey(event);
            if (AlertEvent.STATE_FIRING.equals(event.state())) {
                firing.put(key, new FiringEntry(event));
            } else {
                firing.remove(key);
            }
        }
        if (inhibit != null && !inhibit.list().isEmpty()) {
            for (Map.Entry<String, FiringEntry> e : firing.entrySet()) {
                FiringEntry entry = e.getValue();
                String[] by = computeSuppressed(entry.event, e.getKey());
                entry.suppressed = by != null;
                entry.suppressedBy = by == null ? null : by[0];
                if (entry.suppressed) {
                    entry.event = entry.event.toBuilder()
                            .suppressed(true).suppressedBy(entry.suppressedBy).build();
                } else {
                    entry.event = entry.event.toBuilder().suppressed(false).suppressedBy(null).build();
                }
            }
        }
        for (AlertEvent event : pending) {
            String key = firingKey(event);
            FiringEntry entry = firing.get(key);
            AlertEvent stored = entry != null && AlertEvent.STATE_FIRING.equals(event.state())
                    ? entry.event : event;
            events.add(stored);
            if (!stored.isSuppressed()) {
                notifyEvent(stored, now);
            }
        }
        // 源告警消失后补发此前被抑制的目标告警通知。
        for (Map.Entry<String, FiringEntry> e : firing.entrySet()) {
            FiringEntry entry = e.getValue();
            if (!previouslySuppressed.contains(e.getKey()) || entry.suppressed) {
                continue;
            }
            if (pending.stream().anyMatch(p -> firingKey(p).equals(e.getKey()))) {
                continue;
            }
            notifyEvent(entry.event, now);
        }
        pending.clear();
    }

    /** 生成 firing 索引键：ruleId|node|instance。 */
    private static String firingKey(AlertEvent e) {
        return e.ruleId() + "|" + e.node() + "|" + e.instance();
    }

    /** 返回 {sourceRuleName, sourceKey} 或 null。 */
    private String[] computeSuppressed(AlertEvent target, String selfKey) {
        if (inhibit == null || inhibit.list().isEmpty()) {
            return null;
        }
        Map<String, String> targetLabels = alertLabels(target);
        for (InhibitRule rule : inhibit.list()) {
            if (!rule.target().matches(targetLabels)) {
                continue;
            }
            for (Map.Entry<String, FiringEntry> e : firing.entrySet()) {
                if (e.getKey().equals(selfKey) || !e.getValue().event.state().equals(AlertEvent.STATE_FIRING)) {
                    continue;
                }
                Map<String, String> sourceLabels = alertLabels(e.getValue().event);
                if (!rule.source().matches(sourceLabels) || !equalLabels(targetLabels, rule.equal(), sourceLabels)) {
                    continue;
                }
                return new String[]{e.getValue().event.ruleName(), e.getKey()};
            }
        }
        return null;
    }

    /** 把事件转换为抑制规则匹配用的标签集合。 */
    private static Map<String, String> alertLabels(AlertEvent e) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("name", e.ruleName());
        labels.put("rule", e.ruleId());
        labels.put("host", e.node());
        labels.put("node", e.node());
        labels.put("instance", e.instance());
        labels.put("severity", e.severity());
        labels.put("metric", e.metric());
        return labels;
    }

    /** 比较两个标签集合在指定键上的值是否全部相等。 */
    private static boolean equalLabels(Map<String, String> a, List<String> keys, Map<String, String> b) {
        for (String key : keys) {
            if (!java.util.Objects.equals(a.get(key), b.get(key))) {
                return false;
            }
        }
        return true;
    }

    /** 统一通知出口：分组开启时所有状态都进入分组器（与 Go 版一致），否则逐条通知。 */
    private void notifyEvent(AlertEvent event, long now) {
        if (event.isSuppressed()) {
            return;
        }
        if (grouper != null) {
            grouper.add(event, now);
        } else {
            notifyOnly(event);
        }
    }

    /** 只通知、不落事件：升级与重复提醒使用，避免污染事件列表。 */
    private void notifyOnly(AlertEvent event) {
        if (event.isSuppressed()) {
            return;
        }
        if (maintenance != null && maintenance.isActive(clock.getAsLong())) {
            return;
        }
        try {
            eventListener.accept(event);
        } catch (RuntimeException e) {
            LOG.warn("告警事件通知派发失败: rule={}, event={}", event.ruleName(), event.id(), e);
        }
    }

    /**
     * 已 firing 的告警按升级策略发送一次升级通知，并按 repeatMinutes 周期重复提醒。
     * 升级事件只走通知，不写入时序库（与 Go 版一致）。
     */
    private void maybeEscalate(AlertRule rule, Node node, String instance, double value,
                               State state, long now) {
        Escalation esc = rule.escalation();
        if (esc == null || !esc.enabled() || !state.firing || state.firedAt == 0) {
            return;
        }
        long elapsedMin = (now - state.firedAt) / 60_000;
        if (!state.escalated && elapsedMin >= esc.afterMinutes()) {
            state.escalated = true;
            state.lastRepeat = now;
            notifyEvent(escalationEvent(rule, node, instance, value, now, "[告警升级] "), now);
            return;
        }
        if (state.escalated && esc.repeatMinutes() > 0
                && now - state.lastRepeat >= (long) esc.repeatMinutes() * 60_000) {
            state.lastRepeat = now;
            notifyEvent(escalationEvent(rule, node, instance, value, now, "[重复提醒] "), now);
        }
    }

    /** 构造升级或重复提醒事件；级别与渠道优先取升级策略配置。 */
    private AlertEvent escalationEvent(AlertRule rule, Node node, String instance, double value,
                                       long now, String prefix) {
        Escalation esc = rule.escalation();
        String severity = esc.toSeverity() == null || esc.toSeverity().isEmpty()
                ? rule.severity() : esc.toSeverity();
        List<String> channels = esc.channels() == null || esc.channels().isEmpty()
                ? rule.notifyChannels() : esc.channels();
        String nodeName = node == null ? "" : node.hostname;
        return AlertEvent.builder()
                .id(genEventId())
                .ruleId(rule.id())
                .ruleName(rule.name())
                .ruleType(rule.type() == null || rule.type().isEmpty() ? null : rule.type())
                .node(nodeName)
                .nodeIp(node == null ? null : node.ip)
                .instance(instance)
                .metric(conditionMetric(rule))
                .value(value)
                .operator(rule.operator())
                .threshold(rule.threshold())
                .severity(severity)
                .state(AlertEvent.STATE_FIRING)
                .message(prefix + currentMessage(rule, nodeName, instance, value))
                .startsAt(now)
                .notify(channels)
                .build();
    }

    /** 升级/重复提醒的当前状态描述，按规则类型给出比阈值文案更贴切的说明。 */
    private String currentMessage(AlertRule rule, String node, String instance, double value) {
        String type = rule.type() == null ? "" : rule.type();
        return switch (type) {
            case AlertRule.TYPE_NODE_OFFLINE -> "主机 " + node + " 持续离线超过升级阈值";
            case AlertRule.TYPE_SERVICE_DOWN -> "节点 " + node + " 的 " + rule.service()
                    + " 实例 " + instanceLabel(instance) + " 持续离线";
            case AlertRule.TYPE_CLUSTER_FAULT -> "集群 " + rule.service()
                    + " 状态损坏持续未恢复（实例 " + instanceLabel(instance) + " 节点 " + node + "）";
            default -> triggerMessage(rule, node, value);
        };
    }

    /**
     * 注入外部告警事件（如拨测/证书告警），与规则评估共用抑制、firing 表、落库与通知出口。
     * 调用方负责维护外部状态（如拨测告警的活跃标记），这里只负责统一投递。
     */
    public synchronized void submitExternalEvents(List<AlertEvent> external) {
        if (external == null || external.isEmpty()) {
            return;
        }
        configureGrouping();
        long now = clock.getAsLong();
        pending.addAll(external);
        flushEvents(now);
        if (grouper != null) {
            grouper.flushDue(now);
        }
    }

    /** 执行一轮评估，返回本轮产生的事件数（触发 + 恢复）。 */
    public synchronized int evaluateOnce() {
        long now = clock.getAsLong();
        configureGrouping();
        List<AlertRule> all = rules.list();
        Set<String> active = new HashSet<>();
        int emitted = 0;

        for (AlertRule rule : all) {
            if (!rule.enabled()) {
                continue;
            }
            // 启用即视为活跃：静默只停止评估，不应关闭已有的 firing 告警。
            active.add(rule.id());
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
            String type = rule.type() == null ? "" : rule.type();
            emitted += switch (type) {
                case "", "threshold" -> evalThreshold(rule, now);
                case "node_offline" -> evalNodeOffline(rule, now);
                case "service_down" -> evalServiceDown(rule, now);
                case "role_change" -> evalRoleChange(rule, now);
                case "cluster_fault" -> evalClusterFault(rule, now);
                case "security_event" -> evalSecurityEvents(rule, now);
                case "promql" -> evalPromql(rule, now);
                default -> 0;
            };
        }

        emitted += closeInactiveRules(active, now);
        flushEvents(now);
        if (grouper != null) {
            grouper.flushDue(now);
        }
        try {
            evalObserver.run();
        } catch (RuntimeException e) {
            LOG.warn("告警评估观察回调失败", e);
        }
        return emitted;
    }

    /** 传统阈值规则：逐节点 × 实例比较指标与阈值。 */
    private int evalThreshold(AlertRule rule, long now) {
        int emitted = 0;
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
                        state.firedAt = now;
                        state.escalated = false;
                        state.lastRepeat = 0;
                        emit(fireEvent(rule, node, sample.instance(), sample.value(), now,
                                triggerMessage(rule, node.hostname, sample.value())));
                        emitted++;
                    } else {
                        maybeEscalate(rule, node, sample.instance(), sample.value(), state, now);
                    }
                } else {
                    if (state.firing) {
                        state.firing = false;
                        emit(resolveEvent(rule, node, sample.instance(), sample.value(), now,
                                "节点 " + node.hostname + " 指标 " + conditionMetric(rule)
                                        + " 已恢复（规则：" + rule.name() + "）"));
                        emitted++;
                    }
                    state.aboveSince = 0;
                }
            }
        }
        return emitted;
    }

    /** 主机离线规则：直接读取节点内存状态，离线持续 For 后触发，恢复在线即 resolve。 */
    private int evalNodeOffline(AlertRule rule, long now) {
        int emitted = 0;
        for (Node node : nodes.listHostNodes()) {
            if (!matchesGroup(rule.group(), node.group) || !matchesScope(rule, node.hostname)) {
                continue;
            }
            String key = rule.id() + "|" + node.hostname + "|";
            State state = states.computeIfAbsent(key, k -> new State());
            state.rule = rule;
            if ("offline".equals(node.status)) {
                if (state.aboveSince == 0) {
                    state.aboveSince = now;
                }
                if (!state.firing && now - state.aboveSince >= parseForMillis(rule.forDuration())) {
                    state.firing = true;
                    state.firedAt = now;
                    state.escalated = false;
                    state.lastRepeat = 0;
                    emit(fireEvent(rule, node, "", 0, now,
                            "主机 " + node.hostname + " 已离线（Status=offline，最近心跳 "
                                    + formatTs(node.lastSeen) + "）"));
                    emitted++;
                } else {
                    maybeEscalate(rule, node, "", 0, state, now);
                }
            } else {
                if (state.firing) {
                    state.firing = false;
                    emit(resolveEvent(rule, node, "", 0, now,
                            "主机 " + node.hostname + " 已恢复正常在线"));
                    emitted++;
                }
                state.aboveSince = 0;
            }
        }
        return emitted;
    }

    /**
     * 服务离线规则：基于中间件存活指标（值为 0 即离线），默认 `<= 0.5`，
     * 同一实例存在多条序列时取样本时间最新者，避免离线/恢复序列并存时反复触发。
     */
    private int evalServiceDown(AlertRule rule, long now) {
        String metric = MiddlewareTypes.upMetric(rule.service());
        String op = rule.operator() == null || rule.operator().isEmpty() ? "<=" : rule.operator();
        double threshold = rule.threshold();
        if ("<=".equals(op) && threshold == 0) {
            threshold = 0.5;
        }
        int emitted = 0;
        for (Node node : nodes.listHostNodes()) {
            if (!matchesGroup(rule.group(), node.group) || !matchesScope(rule, node.hostname)) {
                continue;
            }
            List<Sample> samples;
            try {
                samples = latestPerInstance(vm.queryLookback(node.hostname, metric, Map.of(),
                        java.time.Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS)), now);
            } catch (RuntimeException e) {
                LOG.warn("服务离线评估查询失败: node={}, metric={}", node.hostname, metric, e);
                continue;
            }
            for (Sample sample : samples) {
                String key = rule.id() + "|" + node.hostname + "|" + sample.instance();
                State state = states.computeIfAbsent(key, k -> new State());
                state.rule = rule;
                if (compare(op, sample.value(), threshold)) {
                    if (state.aboveSince == 0) {
                        state.aboveSince = now;
                    }
                    if (!state.firing && now - state.aboveSince >= parseForMillis(rule.forDuration())) {
                        state.firing = true;
                        state.firedAt = now;
                        state.escalated = false;
                        state.lastRepeat = 0;
                        emit(fireEvent(rule, node, sample.instance(), sample.value(), now,
                                "节点 " + node.hostname + " 的 " + rule.service() + " 实例 "
                                        + instanceLabel(sample.instance()) + " 服务离线（"
                                        + metric + "=" + formatFloat(sample.value()) + "）"));
                        emitted++;
                    } else {
                        maybeEscalate(rule, node, sample.instance(), sample.value(), state, now);
                    }
                } else {
                    if (state.firing) {
                        state.firing = false;
                        emit(resolveEvent(rule, node, sample.instance(), sample.value(), now,
                                "节点 " + node.hostname + " 的 " + rule.service() + " 实例 "
                                        + instanceLabel(sample.instance()) + " 已恢复正常"));
                        emitted++;
                    }
                    state.aboveSince = 0;
                }
            }
        }
        return emitted;
    }

    /**
     * 主从切换规则：对比实例上一次评估的 role 标签，变化即触发事件型告警，
     * 下一轮角色稳定后自动恢复；重复切换按 For 作为冷却窗口，0 表示每次都触发。
     */
    private int evalRoleChange(AlertRule rule, long now) {
        String metric = MiddlewareTypes.upMetric(rule.service());
        int emitted = 0;
        for (Node node : nodes.listHostNodes()) {
            if (!matchesGroup(rule.group(), node.group) || !matchesScope(rule, node.hostname)) {
                continue;
            }
            List<RoleSample> samples;
            try {
                samples = latestRoleSamples(vm.queryLookback(node.hostname, metric, Map.of(),
                        java.time.Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS)));
            } catch (RuntimeException e) {
                LOG.warn("主从切换评估查询失败: node={}, metric={}", node.hostname, metric, e);
                continue;
            }
            for (RoleSample sample : samples) {
                String key = rule.id() + "|" + node.hostname + "|" + sample.instance();
                State state = states.computeIfAbsent(key, k -> new State());
                state.rule = rule;
                String topology = rule.topology();
                if (topology != null && !topology.isEmpty() && !topology.equals(sample.topology())) {
                    // 拓扑不匹配的实例只记录基线，不参与切换判定。
                    state.lastRole = sample.role();
                    continue;
                }
                String prev = state.lastRole;
                state.lastRole = sample.role();
                if (prev == null || prev.isEmpty()) {
                    continue;
                }
                if (!prev.equals(sample.role())) {
                    long cooldown = parseForMillis(rule.forDuration());
                    if (now - state.aboveSince < cooldown) {
                        continue;
                    }
                    state.aboveSince = now;
                    state.firing = true;
                    emit(fireEvent(rule, node, sample.instance(), 0, now,
                            "节点 " + node.hostname + " 的 " + rule.service() + " 实例 "
                                    + instanceLabel(sample.instance()) + " 发生角色切换："
                                    + roleText(prev) + " -> " + roleText(sample.role())
                                    + "（架构/拓扑=" + sample.topology() + "）"));
                    emitted++;
                } else if (state.firing) {
                    state.firing = false;
                    emit(resolveEvent(rule, node, sample.instance(), 0, now,
                            "节点 " + node.hostname + " 的 " + rule.service() + " 实例 "
                                    + instanceLabel(sample.instance()) + " 角色已稳定为 "
                                    + roleText(sample.role())));
                    emitted++;
                }
            }
        }
        return emitted;
    }

    /**
     * 集群故障规则：按分组聚合成员角色与 MySQL 组视图，判定无主/多主/视图分裂等故障，
     * 并向故障集群的每个成员触发；判定实现见 {@link ClusterFault}。
     */
    private int evalClusterFault(AlertRule rule, long now) {
        List<Node> visible = new ArrayList<>();
        for (Node node : nodes.listHostNodes()) {
            if (matchesGroup(rule.group(), node.group) && matchesScope(rule, node.hostname)) {
                visible.add(node);
            }
        }

        Map<String, List<ClusterFault.Member>> byGroup = new java.util.LinkedHashMap<>();
        for (ClusterFault.Member m : loadClusterMembers(rule.service(), visible)) {
            if (rule.topology() != null && !rule.topology().isEmpty()
                    && !rule.topology().equals(m.topology())) {
                continue;
            }
            String group = m.group() == null || m.group().isEmpty() ? m.instance() : m.group();
            byGroup.computeIfAbsent(group, k -> new ArrayList<>()).add(m);
        }

        int emitted = 0;
        for (Map.Entry<String, List<ClusterFault.Member>> entry : byGroup.entrySet()) {
            String group = entry.getKey();
            List<ClusterFault.Member> members = entry.getValue();
            String fault = ClusterFault.classify(members);
            for (ClusterFault.Member m : members) {
                String key = rule.id() + "|" + m.node() + "|" + m.instance();
                State state = states.computeIfAbsent(key, k -> new State());
                state.rule = rule;
                if (!fault.isEmpty()) {
                    if (state.aboveSince == 0) {
                        state.aboveSince = now;
                    }
                    if (!state.firing && now - state.aboveSince >= parseForMillis(rule.forDuration())) {
                        state.firing = true;
                        state.firedAt = now;
                        state.escalated = false;
                        state.lastRepeat = 0;
                        emit(fireEvent(rule, nodeByName(m.node()), m.instance(), m.value(), now,
                                "集群 " + group + "（" + rule.service() + "）状态损坏：" + fault
                                        + "（实例 " + instanceLabel(m.instance()) + " 节点 " + m.node() + "）"));
                        emitted++;
                    } else {
                        maybeEscalate(rule, nodeByName(m.node()), m.instance(), m.value(), state, now);
                    }
                } else {
                    if (state.firing) {
                        state.firing = false;
                        emit(resolveEvent(rule, nodeByName(m.node()), m.instance(), m.value(), now,
                                "集群 " + group + "（" + rule.service() + "）已恢复正常"));
                        emitted++;
                    }
                    state.aboveSince = 0;
                }
            }
        }
        return emitted;
    }

    /** 按主机名查询节点，不存在返回 null。 */
    private Node nodeByName(String hostname) {
        return nodes.get(hostname).orElse(null);
    }

    /** 读取可见节点上的集群成员；MySQL 额外读取 GR 单主模式与组视图。 */
    private List<ClusterFault.Member> loadClusterMembers(String service, List<Node> visible) {
        String metric = MiddlewareTypes.upMetric(service);
        boolean withGr = "mysql".equals(service);
        List<ClusterFault.Member> out = new ArrayList<>();
        for (Node node : visible) {
            GrMeta gr = withGr ? loadGrMeta(node.hostname) : new GrMeta(Map.of(), Map.of(), Map.of());
            List<RoleSample> samples;
            try {
                samples = latestRoleSamples(vm.queryLookback(node.hostname, metric, Map.of(),
                        java.time.Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS)));
            } catch (RuntimeException e) {
                LOG.warn("集群成员查询失败: node={}, metric={}", node.hostname, metric, e);
                continue;
            }
            for (RoleSample s : samples) {
                out.add(new ClusterFault.Member(node.hostname, s.instance(), s.group(), s.role(),
                        s.topology(), s.value() > 0.5, s.value(), gr.modes().get(s.instance()),
                        gr.views().get(s.instance()), gr.states().get(s.instance())));
            }
        }
        return out;
    }

    /** 读取某节点上各 MySQL 实例的 GR 单主模式与最新一轮组视图。 */
    private GrMeta loadGrMeta(String node) {
        Map<String, Boolean> modes = new HashMap<>();
        Map<String, List<String>> views = new HashMap<>();
        Map<String, Map<String, String>> states = new HashMap<>();

        try {
            List<Series> series = vm.queryLookback(node, "mysql_gr_single_primary_mode", Map.of(),
                    java.time.Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS));
            Map<String, Long> latestTs = new HashMap<>();
            for (Series s : series) {
                Map<String, String> labels = s.labels() == null ? Map.of() : s.labels();
                String instance = labels.getOrDefault("instance", "");
                Point last = newestPoint(s.points());
                if (instance.isEmpty() || last == null) {
                    continue;
                }
                Long prev = latestTs.get(instance);
                if (prev != null && last.timestamp() <= prev) {
                    continue;
                }
                latestTs.put(instance, last.timestamp());
                modes.put(instance, last.value() > 0.5);
            }
        } catch (RuntimeException e) {
            LOG.warn("读取 GR 单主模式失败: node={}", node, e);
        }

        try {
            List<Series> series = vm.queryLookback(node, "mysql_gr_view_member", Map.of(),
                    java.time.Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS));
            // 同一观察者一轮采集的各成员序列时间戳相同；回看窗口里可能残留上一轮成员，
            // 只采纳该观察者最新时间戳那一轮的成员，否则会把旧成员并进来、掩盖真实分裂。
            Map<String, Map<String, Long>> memberTs = new HashMap<>();
            Map<String, Long> latestTs = new HashMap<>();
            Map<String, Map<String, String>> memberState = new HashMap<>();
            for (Series s : series) {
                Map<String, String> labels = s.labels() == null ? Map.of() : s.labels();
                String instance = labels.getOrDefault("instance", "");
                String member = labels.getOrDefault("member", "");
                Point last = newestPoint(s.points());
                if (instance.isEmpty() || member.isEmpty() || last == null) {
                    continue;
                }
                Map<String, Long> byMember = memberTs.computeIfAbsent(instance, k -> new HashMap<>());
                Map<String, String> byState = memberState.computeIfAbsent(instance, k -> new HashMap<>());
                Long prev = byMember.get(member);
                if (prev == null || last.timestamp() > prev) {
                    byMember.put(member, last.timestamp());
                    byState.put(member, grStateText(last.value()));
                }
                latestTs.merge(instance, last.timestamp(), Math::max);
            }
            for (Map.Entry<String, Map<String, Long>> e : memberTs.entrySet()) {
                String instance = e.getKey();
                long latest = latestTs.getOrDefault(instance, 0L);
                List<String> members = new ArrayList<>();
                Map<String, String> viewStates = new HashMap<>();
                for (Map.Entry<String, Long> me : e.getValue().entrySet()) {
                    if (me.getValue() != latest) {
                        continue;
                    }
                    members.add(me.getKey());
                    String state = memberState.get(instance).get(me.getKey());
                    if (state != null) {
                        viewStates.put(me.getKey(), state);
                    }
                }
                members.sort(String::compareTo);
                views.put(instance, members);
                states.put(instance, viewStates);
            }
        } catch (RuntimeException e) {
            LOG.warn("读取 GR 组视图失败: node={}", node, e);
        }

        return new GrMeta(modes, views, states);
    }

    /** 返回点列表中时间戳最新的点，无点或 null 时返回 null。 */
    private static Point newestPoint(List<Point> points) {
        Point latest = null;
        if (points != null) {
            for (Point p : points) {
                if (latest == null || p.timestamp() > latest.timestamp()) {
                    latest = p;
                }
            }
        }
        return latest;
    }

    /** 把 GR 成员状态数值映射为 ONLINE/RECOVERING/OFFLINE。 */
    private static String grStateText(double value) {
        if (value >= 0.75) {
            return "ONLINE";
        }
        if (value >= 0.25) {
            return "RECOVERING";
        }
        return "OFFLINE";
    }

    /**
     * 安全事件规则：从上报队列按类别匹配事件并触发事件型告警；同一规则对同一事件只处理一次，
     * SSH 登录失败/无效用户/认证中断仅保留日志，不触发告警。
     */
    private int evalSecurityEvents(AlertRule rule, long now) {
        if (securityEvents == null) {
            return 0;
        }
        int emitted = 0;
        for (Node node : nodes.listHostNodes()) {
            if (!matchesGroup(rule.group(), node.group) || !matchesScope(rule, node.hostname)) {
                continue;
            }
            for (ReportPayload.SecurityEvent source : securityEvents.eventsFor(node.hostname)) {
                if (rule.category() != null && !rule.category().isEmpty()
                        && !rule.category().equals(source.category)) {
                    continue;
                }
                if (!shouldAlertSecurityEvent(source)) {
                    securityEvents.remove(node.hostname, source.id);
                    continue;
                }
                String key = rule.id() + "|" + source.node + "|" + source.id;
                if (securityRuleEvents.containsKey(key)) {
                    securityEvents.remove(node.hostname, source.id);
                    continue;
                }
                securityRuleEvents.put(key, now);
                String message = source.message == null || source.message.isBlank()
                        ? "节点 " + source.node + " 发生安全事件：" + securityCategoryName(source.category)
                        : source.message;
                emit(AlertEvent.builder()
                        .id("security-rule-" + source.id)
                        .ruleId(rule.id())
                        .ruleName(rule.name())
                        .ruleType(rule.type())
                        .node(source.node)
                        .nodeIp(source.nodeIp)
                        .instance(source.id)
                        .metric("security_event")
                        .value(1)
                        .operator("==")
                        .threshold(1)
                        .severity(rule.severity())
                        .state(AlertEvent.STATE_FIRING)
                        .message(message)
                        .startsAt(now)
                        .notify(rule.notifyChannels())
                        .build());
                State state = states.computeIfAbsent(key, k -> new State());
                state.rule = rule;
                state.firing = true;
                state.aboveSince = now;
                securityEvents.remove(node.hostname, source.id);
                emitted++;
            }
        }
        return emitted;
    }

    /** SSH 审计中的登录失败、无效用户与认证中断只作安全日志，不触发告警。 */
    static boolean shouldAlertSecurityEvent(ReportPayload.SecurityEvent event) {
        if (!"ssh_audit".equals(event.category)) {
            return true;
        }
        if (event.detail == null) {
            return true;
        }
        String result = event.detail.get("result");
        return result == null || !("failed".equals(result) || "invalid".equals(result)
                || "closed".equals(result));
    }

    /** 安全事件类别中文名，未知类别原样返回。 */
    static String securityCategoryName(String category) {
        if (category == null) {
            return "";
        }
        return switch (category) {
            case "ssh_bruteforce" -> "SSH 暴力破解";
            case "ssh_audit" -> "SSH 登录审计";
            case "fim" -> "文件完整性";
            case "process_anomaly" -> "异常进程";
            case "sudo_audit" -> "sudo 提权审计";
            default -> category;
        };
    }

    /**
     * PromQL 规则：表达式返回的每条序列就是一条告警实例，序列存在即触发、消失即恢复。
     * 条件写在表达式里，因此不再单独比较阈值。
     */
    private int evalPromql(AlertRule rule, long now) {
        List<Series> series;
        try {
            series = vm.queryExpr(rule.expr());
        } catch (RuntimeException e) {
            // 查询失败保持上一轮状态：既不触发也不恢复，避免时序库抖动造成误恢复。
            LOG.warn("PromQL 规则评估失败，保持上一轮状态: rule={}", rule.name(), e);
            return 0;
        }

        // 先记录完整结果里出现过的序列，再截断：被截掉的序列只是本轮没评估，
        // 不能当成「已消失」而恢复，否则多条序列争抢名额时会反复触发/恢复。
        Set<String> seen = new HashSet<>();
        for (Series s : series) {
            Map<String, String> labels = s.labels() == null ? Map.of() : s.labels();
            seen.add(rule.id() + "|" + labels.getOrDefault("node", "") + "|" + seriesIdentity(labels));
        }

        List<Series> evaluated = series;
        if (evaluated.size() > MAX_PROMQL_SERIES) {
            List<Series> sorted = new ArrayList<>(evaluated);
            sorted.sort(Comparator.comparing(s -> seriesIdentity(
                    s.labels() == null ? Map.of() : s.labels())));
            evaluated = sorted.subList(0, MAX_PROMQL_SERIES);
            LOG.warn("PromQL 结果超过上限，已截断: rule={}, count={}, limit={}",
                    rule.name(), series.size(), MAX_PROMQL_SERIES);
        }

        int emitted = 0;
        for (Series s : evaluated) {
            Map<String, String> labels = s.labels() == null ? Map.of() : s.labels();
            String nodeName = labels.getOrDefault("node", "");
            Node node = null;
            if (!nodeName.isEmpty()) {
                // 带 node 标签的序列按节点归属，受规则的分组/范围约束；
                // 不带 node 的是集群级序列，不受节点范围限制。
                node = nodes.get(nodeName).orElse(null);
                if (node == null || !matchesGroup(rule.group(), node.group)
                        || !matchesScope(rule, nodeName)) {
                    continue;
                }
            }
            String id = seriesIdentity(labels);
            String key = rule.id() + "|" + nodeName + "|" + id;
            State state = states.computeIfAbsent(key, k -> new State());
            state.rule = rule;
            if (state.aboveSince == 0) {
                state.aboveSince = now;
            }
            double value = lastValue(s);
            if (!state.firing && now - state.aboveSince >= parseForMillis(rule.forDuration())) {
                state.firing = true;
                state.firedAt = now;
                state.escalated = false;
                state.lastRepeat = 0;
                emit(fireEvent(rule, node, id, value, now, promQLMessage(rule, id, value)));
                emitted++;
            } else {
                maybeEscalate(rule, node, id, value, state, now);
            }
        }

        // 本轮未出现的序列 = 已恢复；只扫描本规则的状态键，避免误伤其它规则。
        String prefix = rule.id() + "|";
        for (Map.Entry<String, State> entry : new ArrayList<>(states.entrySet())) {
            String key = entry.getKey();
            State state = entry.getValue();
            if (!key.startsWith(prefix) || !state.firing || seen.contains(key)) {
                continue;
            }
            String[] parts = key.split("\\|", 3);
            String nodeName = parts.length > 1 ? parts[1] : "";
            String id = parts.length > 2 ? parts[2] : "";
            Node node = nodeName.isEmpty() ? null : nodes.get(nodeName).orElse(null);
            state.firing = false;
            state.aboveSince = 0;
            emit(resolveEvent(rule, node, id, 0, now,
                    "PromQL 规则「" + rule.name() + "」已恢复：" + displaySeriesId(id)));
            emitted++;
        }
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
                    AlertRule rule = state.rule;
                    Node nodeObj = node.isEmpty() ? null : nodes.get(node).orElse(null);
                    emit(AlertEvent.builder()
                            .id(genEventId())
                            .ruleId(ruleId)
                            .ruleName(rule == null ? "" : rule.name())
                            .ruleType(rule == null || rule.type() == null || rule.type().isEmpty()
                                    ? null : rule.type())
                            .node(node)
                            .nodeIp(nodeObj == null ? null : nodeObj.ip)
                            .instance(instance)
                            .metric(rule == null ? "" : conditionMetric(rule))
                            .operator(rule == null ? "" : rule.operator())
                            .threshold(rule == null ? 0 : rule.threshold())
                            .severity(rule == null ? "" : rule.severity())
                            .state(AlertEvent.STATE_RESOLVED)
                            .message("规则已停用或删除，告警状态已关闭")
                            .notify(rule == null ? null : rule.notifyChannels())
                            .endsAt(now)
                            .build());
                    emitted++;
                }
                it.remove();
            }
        }
        // 停用/删除的安全事件规则不再需要去重缓存，避免内存长期增长。
        securityRuleEvents.keySet().removeIf(key -> !active.contains(key.split("\\|", 2)[0]));
        return emitted;
    }

    /** 构造 firing 状态事件。 */
    private AlertEvent fireEvent(AlertRule rule, Node node, String instance, double value,
                                 long now, String message) {
        return AlertEvent.builder()
                .id(genEventId())
                .ruleId(rule.id())
                .ruleName(rule.name())
                .ruleType(rule.type() == null || rule.type().isEmpty() ? null : rule.type())
                .node(node == null ? "" : node.hostname)
                .nodeIp(node == null ? null : node.ip)
                .instance(instance)
                .metric(conditionMetric(rule))
                .value(value)
                .operator(rule.operator())
                .threshold(rule.threshold())
                .severity(rule.severity())
                .state(AlertEvent.STATE_FIRING)
                .message(message)
                .startsAt(now)
                .notify(rule.notifyChannels())
                .build();
    }

    /** 构造 resolved 状态事件。 */
    private AlertEvent resolveEvent(AlertRule rule, Node node, String instance, double value,
                                    long now, String message) {
        return AlertEvent.builder()
                .id(genEventId())
                .ruleId(rule.id())
                .ruleName(rule.name())
                .ruleType(rule.type() == null || rule.type().isEmpty() ? null : rule.type())
                .node(node == null ? "" : node.hostname)
                .nodeIp(node == null ? null : node.ip)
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

    /** 查询节点某指标的即时值，按实例返回最新样本；查询失败返回空列表。 */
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

    /**
     * 按实例聚合存活指标样本：每个实例只保留窗口内时间戳最新的点，
     * 返回顺序按实例首次出现顺序，保证评估稳定。
     */
    static List<Sample> latestPerInstance(List<Series> series, long now) {
        Map<String, Sample> best = new java.util.LinkedHashMap<>();
        Map<String, Long> bestTs = new HashMap<>();
        for (Series s : series) {
            Point latest = null;
            if (s.points() != null) {
                for (Point p : s.points()) {
                    if (p.timestamp() < now - FRESH_SAMPLE_WINDOW_MS) {
                        continue;
                    }
                    if (latest == null || p.timestamp() > latest.timestamp()) {
                        latest = p;
                    }
                }
            }
            if (latest == null) {
                continue;
            }
            String instance = s.labels() == null ? "" : s.labels().getOrDefault("instance", "");
            Long prev = bestTs.get(instance);
            if (prev == null || latest.timestamp() > prev) {
                best.put(instance, new Sample(instance, latest.value()));
                bestTs.put(instance, latest.timestamp());
            }
        }
        return new ArrayList<>(best.values());
    }

    /**
     * 按实例聚合角色样本：同一实例存在多条序列（如切主 staleness 期新旧 role 并存）时，
     * 只保留数据点时间戳最新者。
     */
    static List<RoleSample> latestRoleSamples(List<Series> series) {
        Map<String, RoleSample> best = new java.util.LinkedHashMap<>();
        Map<String, Long> bestTs = new HashMap<>();
        for (Series s : series) {
            Map<String, String> labels = s.labels() == null ? Map.of() : s.labels();
            String instance = labels.getOrDefault("instance", "");
            Point latest = null;
            if (s.points() != null) {
                for (Point p : s.points()) {
                    if (latest == null || p.timestamp() > latest.timestamp()) {
                        latest = p;
                    }
                }
            }
            long ts = latest == null ? 0 : latest.timestamp();
            double value = latest == null ? 0 : latest.value();
            Long prev = bestTs.get(instance);
            if (prev == null || ts > prev) {
                best.put(instance, new RoleSample(instance, labels.getOrDefault("role", ""),
                        labels.getOrDefault("group", ""), labels.getOrDefault("topology", ""), value));
                bestTs.put(instance, ts);
            }
        }
        return new ArrayList<>(best.values());
    }

    /** 角色中文展示文本。 */
    static String roleText(String role) {
        return switch (role) {
            case "PRIMARY", "primary", "master" -> "主库(PRIMARY)";
            case "SECONDARY", "secondary", "slave" -> "从库(SECONDARY)";
            default -> role;
        };
    }

    /** 实例展示文本，空实例显示为 (默认)。 */
    static String instanceLabel(String instance) {
        return instance == null || instance.isEmpty() ? "(默认)" : instance;
    }

    /** 取序列最新点的值；没有点时按 0 处理。 */
    static double lastValue(Series series) {
        Point latest = null;
        if (series.points() != null) {
            for (Point p : series.points()) {
                if (latest == null || p.timestamp() > latest.timestamp()) {
                    latest = p;
                }
            }
        }
        return latest == null ? 0 : latest.value();
    }

    /** 序列身份：标签按 key 排序后以 k=v 逗号连接，保证同一序列每轮稳定。 */
    static String seriesIdentity(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return "";
        }
        List<String> keys = new ArrayList<>(labels.keySet());
        keys.sort(Comparator.naturalOrder());
        StringBuilder sb = new StringBuilder();
        for (String key : keys) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(key).append('=').append(labels.get(key));
        }
        return sb.toString();
    }

    /** 序列 ID 展示文本，空 ID 显示为 (全局)。 */
    static String displaySeriesId(String id) {
        return id == null || id.isEmpty() ? "(全局)" : id;
    }

    /** 生成 PromQL 规则触发消息。 */
    static String promQLMessage(AlertRule rule, String id, double value) {
        return "PromQL 规则「" + rule.name() + "」命中：" + displaySeriesId(id)
                + " = " + formatFloat(value);
    }

    /** 毫秒时间戳格式化为可读时间，非正数返回「未知」。 */
    static String formatTs(long millis) {
        if (millis <= 0) {
            return "未知";
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
                .format(TS_FORMAT);
    }

    /** 判断节点分组是否满足规则的分组条件（规则未指定分组时视为匹配）。 */
    private static boolean matchesGroup(String ruleGroup, String nodeGroup) {
        return ruleGroup == null || ruleGroup.isEmpty() || ruleGroup.equals(nodeGroup);
    }

    /** 判断节点是否满足规则的节点范围（scope=specified 时需在 nodes 列表中）。 */
    private static boolean matchesScope(AlertRule rule, String node) {
        if (!"specified".equals(rule.scope())) {
            return true;
        }
        return rule.nodes() != null && rule.nodes().contains(node);
    }

    /** 按运算符比较两个数值，未知运算符返回 false。 */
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

    /** 事件中展示的条件指标：PromQL 规则用表达式，其余用指标名。 */
    static String conditionMetric(AlertRule rule) {
        return "promql".equals(rule.type()) ? rule.expr() : rule.metric();
    }

    /** 生成阈值规则的触发消息。 */
    static String triggerMessage(AlertRule rule, String node, double value) {
        return "节点 " + node + " 指标 " + conditionMetric(rule) + " = " + formatFloat(value)
                + " " + rule.operator() + " 阈值 " + formatFloat(rule.threshold())
                + "（规则：" + rule.name() + "）";
    }

    /** 数值格式化为两位小数（固定 Locale）。 */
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

    /**
     * 判断当前时间是否落在任一静默时段内。
     * 支持跨零点时段（如 22:00-06:00）；时段按本地时区计算，days 为空表示每天生效。
     *
     * @param periods 静默时段配置列表，可为空
     * @param nowMillis 当前时间戳（毫秒）
     * @return 处于静默时段返回 true
     */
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

    /** 把 "HH:MM" 解析为当日分钟数，非法格式返回 -1。 */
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

    /** 生成进程内唯一的事件 ID。 */
    static String genEventId() {
        return "e-" + Long.toString(System.nanoTime(), 36) + "-"
                + Long.toString(EVENT_SEQ.incrementAndGet(), 36);
    }
}
