package com.inspur.beichen.alert;

import com.inspur.beichen.dial.DialAlertSink;
import com.inspur.beichen.dial.DialResult;
import com.inspur.beichen.dial.DialTask;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 拨测告警联动：把拨测故障/恢复、SSL 证书到期预警以及任务生命周期对账
 * 转成统一告警中心事件，经 {@link AlertEvaluator#submitExternalEvents} 走同一套
 * 抑制、落库、通知与分组流程。
 */
public class DialAlertBridge implements DialAlertSink {

    /** 证书预警重复提醒的最小间隔（1 天）。 */
    private static final long DAY_MS = 24L * 3600 * 1000;
    /** 任务被删除/停用/目标变更时发出的恢复事件文案。 */
    private static final String RECONCILE_MESSAGE = "拨测任务已删除、停用或目标已变更，告警状态已关闭";

    /**
     * 证书预警活跃状态。
     *
     * @param severity   当前预警级别
     * @param lastNotify 上次发出预警通知的时间戳
     * @param template   最近一次发出的告警事件，对账关闭时作为恢复事件的模板
     */
    private record CertState(String severity, long lastNotify, AlertEvent template) {
    }

    /** 告警评估器，用于提交外部事件走统一告警流程。 */
    private final AlertEvaluator evaluator;
    /** 时钟源，测试可注入固定时间。 */
    private final LongSupplier clock;
    /** 事件存储，用于重启后恢复活跃状态（可为 null）。 */
    private final AlertEventStore events;
    /** 保护 dialFiring 与 certActive 的互斥锁。 */
    private final Object lock = new Object();
    /** 活跃拨测故障事件，键 {@code dialtest:<taskId>}。 */
    private final Map<String, AlertEvent> dialFiring = new LinkedHashMap<>();
    /** 证书预警状态，键 {@code cert:<taskId>}。 */
    private final Map<String, CertState> certActive = new LinkedHashMap<>();

    /**
     * 构造桥接器（不启用重启恢复）。
     *
     * @param evaluator 告警评估器
     * @param clock     时钟源，null 时使用系统时钟
     */
    public DialAlertBridge(AlertEvaluator evaluator, LongSupplier clock) {
        this(evaluator, clock, null);
    }

    /**
     * 构造桥接器并从事件存储恢复活跃状态。
     *
     * @param evaluator 告警评估器
     * @param clock     时钟源，null 时使用系统时钟
     * @param events    事件存储，可为 null
     */
    public DialAlertBridge(AlertEvaluator evaluator, LongSupplier clock, AlertEventStore events) {
        this.evaluator = evaluator;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.events = events;
        restoreActiveState();
    }

    /**
     * 从持久化告警事件恢复重启前的拨测故障与证书预警状态，
     * 避免重启后同一故障/预警重复触发。
     */
    private void restoreActiveState() {
        if (events == null) {
            return;
        }
        List<AlertEvent> active;
        try {
            active = events.active();
        } catch (RuntimeException e) {
            return;
        }
        long now = clock.getAsLong();
        synchronized (lock) {
            for (AlertEvent ev : active) {
                if (ev == null || ev.ruleId() == null) {
                    continue;
                }
                if (ev.ruleId().startsWith("dialtest-")) {
                    String taskId = ev.ruleId().substring("dialtest-".length());
                    if (!taskId.isEmpty()) {
                        dialFiring.put("dialtest:" + taskId, ev);
                    }
                } else if (ev.ruleId().startsWith("dialcert-")) {
                    String taskId = ev.ruleId().substring("dialcert-".length());
                    if (!taskId.isEmpty()) {
                        certActive.put("cert:" + taskId, new CertState(ev.severity(), now, ev));
                    }
                }
            }
        }
    }

    /**
     * 处理拨测结果：故障时首次触发事件，恢复时仅在存在活跃故障时补发恢复事件。
     *
     * @param task   拨测任务
     * @param result 拨测结果
     * @param up     本次拨测是否成功
     */
    @Override
    public void emitDialAlert(DialTask task, DialResult result, boolean up) {
        String severity = normalizeSeverity(task.severity());
        long now = clock.getAsLong();
        String key = "dialtest:" + task.id();
        AlertEvent event;
        synchronized (lock) {
            if (!up) {
                if (dialFiring.containsKey(key)) {
                    return;
                }
                event = AlertEvent.builder()
                        .id("dial-" + task.id() + "-" + Long.toString(now, 36))
                        .ruleId("dialtest-" + task.id())
                        .ruleName("拨测 - " + task.name())
                        .node(task.target())
                        .metric("dial_test_up")
                        .value(0)
                        .operator("==")
                        .threshold(1)
                        .severity(severity)
                        .state(AlertEvent.STATE_FIRING)
                        .message(dialMessage(task, result))
                        .startsAt(now)
                        .notify(List.copyOf(task.notifyChannels()))
                        .build();
                dialFiring.put(key, event);
            } else {
                AlertEvent prior = dialFiring.remove(key);
                if (prior == null) {
                    return;
                }
                event = AlertEvent.builder()
                        .id("dialr-" + task.id() + "-" + Long.toString(now, 36))
                        .ruleId("dialtest-" + task.id())
                        .ruleName("拨测 - " + task.name())
                        .node(prior.node())
                        .metric("dial_test_up")
                        .value(1)
                        .operator("==")
                        .threshold(1)
                        .severity(severity)
                        .state(AlertEvent.STATE_RESOLVED)
                        .message("拨测恢复：" + task.name() + " (" + task.type() + " " + task.target()
                                + ") 已恢复正常")
                        .endsAt(now)
                        .notify(List.copyOf(task.notifyChannels()))
                        .build();
            }
        }
        evaluator.submitExternalEvents(List.of(event));
    }

    /**
     * 处理 SSL 证书到期预警：按剩余天数判定 warning/critical，
     * 级别升级或满一天未提醒时再次发出，恢复有效后发恢复事件。
     *
     * @param task   拨测任务
     * @param result 拨测结果（需携带证书到期时间）
     */
    @Override
    public void emitCertAlert(DialTask task, DialResult result) {
        if (result.certNotAfter() <= 0) {
            return;
        }
        long now = clock.getAsLong();
        int warnDays = task.effectiveCertWarnDays();
        int critDays = task.effectiveCertCritDays();
        double days = result.certExpiry();
        String severity;
        if (days <= critDays) {
            severity = "critical";
        } else if (days <= warnDays) {
            severity = "warning";
        } else {
            severity = "";
        }
        String key = "cert:" + task.id();
        AlertEvent event = null;
        synchronized (lock) {
            CertState st = certActive.get(key);
            if (severity.isEmpty()) {
                if (st != null) {
                    certActive.remove(key);
                    event = certEvent(task, result, false, st.severity, warnDays, now);
                }
            } else if (st == null) {
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
                certActive.put(key, new CertState(severity, now, event));
            } else if (sevMoreSevere(severity, st.severity)) {
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
                certActive.put(key, new CertState(severity, now, event));
            } else if (now - st.lastNotify >= DAY_MS) {
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
                certActive.put(key, new CertState(severity, now, event));
            }
        }
        if (event != null) {
            evaluator.submitExternalEvents(List.of(event));
        }
    }

    /**
     * 与当前任务列表对账：对已删除、停用或目标变更的任务补发恢复事件。
     *
     * @param tasks 当前有效拨测任务列表
     */
    @Override
    public void reconcileTasks(List<DialTask> tasks) {
        Map<String, DialTask> active = new HashMap<>();
        if (tasks != null) {
            for (DialTask task : tasks) {
                if (task.enabled()) {
                    active.put(task.id(), task);
                }
            }
        }
        long now = clock.getAsLong();
        List<AlertEvent> resolved = new ArrayList<>();
        synchronized (lock) {
            Iterator<Map.Entry<String, AlertEvent>> it = dialFiring.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, AlertEvent> entry = it.next();
                AlertEvent ev = entry.getValue();
                String ruleId = ev.ruleId();
                String taskId = ruleId.startsWith("dialtest-")
                        ? ruleId.substring("dialtest-".length()) : "";
                DialTask task = active.get(taskId);
                if (task != null && task.target().equals(ev.node())) {
                    continue;
                }
                it.remove();
                resolved.add(ev.toBuilder()
                        .state(AlertEvent.STATE_RESOLVED)
                        .startsAt(0)
                        .endsAt(now)
                        .message(RECONCILE_MESSAGE)
                        .build());
            }
            // 证书预警同样随任务删除、停用或目标变更关闭，避免留下永不恢复的 dialcert- 告警。
            Iterator<Map.Entry<String, CertState>> certIt = certActive.entrySet().iterator();
            while (certIt.hasNext()) {
                Map.Entry<String, CertState> entry = certIt.next();
                AlertEvent ev = entry.getValue().template();
                String ruleId = ev.ruleId() == null ? "" : ev.ruleId();
                String taskId = ruleId.startsWith("dialcert-")
                        ? ruleId.substring("dialcert-".length()) : "";
                DialTask task = active.get(taskId);
                if (task != null && task.target().equals(ev.node())) {
                    continue;
                }
                certIt.remove();
                resolved.add(ev.toBuilder()
                        .state(AlertEvent.STATE_RESOLVED)
                        .startsAt(0)
                        .endsAt(now)
                        .message(RECONCILE_MESSAGE)
                        .build());
            }
        }
        if (!resolved.isEmpty()) {
            evaluator.submitExternalEvents(resolved);
        }
    }

    /**
     * 拨测成功但此前未走过正常恢复流程时，补发恢复事件。
     *
     * @param task   拨测任务
     * @param result 拨测结果
     */
    @Override
    public void reconcileSuccess(DialTask task, DialResult result) {
        long now = clock.getAsLong();
        AlertEvent resolved;
        synchronized (lock) {
            AlertEvent ev = dialFiring.remove("dialtest:" + task.id());
            if (ev == null) {
                return;
            }
            resolved = ev.toBuilder()
                    .state(AlertEvent.STATE_RESOLVED)
                    .startsAt(0)
                    .endsAt(now)
                    .message("拨测恢复：" + task.name() + " (" + task.type() + " " + task.target()
                            + ") 已恢复正常")
                    .build();
        }
        evaluator.submitExternalEvents(List.of(resolved));
    }

    /** 构造证书到期告警或恢复事件。 */
    private AlertEvent certEvent(DialTask task, DialResult result, boolean firing,
                                 String severity, int thresholdDays, long now) {
        String expiry = result.certNotAfter() > 0
                ? LocalDate.ofInstant(Instant.ofEpochMilli(result.certNotAfter()),
                        ZoneId.systemDefault()).toString()
                : "未知";
        String message;
        if (firing) {
            if (result.certExpiry() < 0) {
                message = "SSL 证书已过期：" + task.name() + " (" + task.type() + " "
                        + task.target() + ") 证书于 " + expiry + " 到期，请立即更新";
            } else {
                message = "SSL 证书即将过期：" + task.name() + " (" + task.type() + " "
                        + task.target() + ") 剩余 " + (int) result.certExpiry()
                        + " 天（到期日 " + expiry + "），请尽快更新";
            }
        } else {
            message = "SSL 证书恢复正常：" + task.name() + " (" + task.type() + " "
                    + task.target() + ") 证书有效（到期日 " + expiry + "）";
        }
        AlertEvent.Builder builder = AlertEvent.builder()
                .id("cert-" + task.id() + "-" + Long.toString(now, 36))
                .ruleId("dialcert-" + task.id())
                .ruleName("证书过期 - " + task.name())
                .node(task.target())
                .metric("dial_test_cert_expiry")
                .value(result.certExpiry())
                .operator("<=")
                .threshold(thresholdDays)
                .severity(severity)
                .message(message)
                .notify(List.copyOf(task.notifyChannels()));
        if (firing) {
            builder.state(AlertEvent.STATE_FIRING).startsAt(now);
        } else {
            builder.state(AlertEvent.STATE_RESOLVED).endsAt(now);
        }
        return builder.build();
    }

    /** 生成拨测失败消息，有错误详情时追加在破折号后。 */
    private static String dialMessage(DialTask task, DialResult result) {
        String base = "拨测失败：" + task.name() + " (" + task.type() + " " + task.target() + ")";
        if (result.error() != null && !result.error().isEmpty()) {
            return base + " - " + result.error();
        }
        return base;
    }

    /** 归一化告警级别，非法值回退为 warning。 */
    private static String normalizeSeverity(String severity) {
        if ("critical".equals(severity) || "warning".equals(severity) || "info".equals(severity)) {
            return severity;
        }
        return "warning";
    }

    /** 返回触发当前预警级别对应的阈值天数（critical 用 crit，否则用 warn）。 */
    private static int daysToThreshold(double days, int warn, int crit) {
        return days <= crit ? crit : warn;
    }

    /** 判断级别 a 是否比级别 b 更严重。 */
    private static boolean sevMoreSevere(String a, String b) {
        return severityRank(a) > severityRank(b);
    }

    /** 级别严重度排序：critical=3，warning=2，info=1，其余=0。 */
    private static int severityRank(String severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity) {
            case "critical" -> 3;
            case "warning" -> 2;
            case "info" -> 1;
            default -> 0;
        };
    }
}
