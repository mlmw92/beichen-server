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

    private static final long DAY_MS = 24L * 3600 * 1000;
    private static final String RECONCILE_MESSAGE = "拨测任务已删除、停用或目标已变更，告警状态已关闭";

    private record CertState(String severity, long lastNotify) {
    }

    private final AlertEvaluator evaluator;
    private final LongSupplier clock;
    private final AlertEventStore events;
    private final Object lock = new Object();
    /** 活跃拨测故障事件，键 {@code dialtest:<taskId>}。 */
    private final Map<String, AlertEvent> dialFiring = new LinkedHashMap<>();
    /** 证书预警状态，键 {@code cert:<taskId>}。 */
    private final Map<String, CertState> certActive = new LinkedHashMap<>();

    public DialAlertBridge(AlertEvaluator evaluator, LongSupplier clock) {
        this(evaluator, clock, null);
    }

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
                        certActive.put("cert:" + taskId, new CertState(ev.severity(), now));
                    }
                }
            }
        }
    }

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
                certActive.put(key, new CertState(severity, now));
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
            } else if (sevMoreSevere(severity, st.severity)) {
                certActive.put(key, new CertState(severity, now));
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
            } else if (now - st.lastNotify >= DAY_MS) {
                certActive.put(key, new CertState(severity, now));
                event = certEvent(task, result, true, severity,
                        daysToThreshold(days, warnDays, critDays), now);
            }
        }
        if (event != null) {
            evaluator.submitExternalEvents(List.of(event));
        }
    }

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
        }
        if (!resolved.isEmpty()) {
            evaluator.submitExternalEvents(resolved);
        }
    }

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

    private static String dialMessage(DialTask task, DialResult result) {
        String base = "拨测失败：" + task.name() + " (" + task.type() + " " + task.target() + ")";
        if (result.error() != null && !result.error().isEmpty()) {
            return base + " - " + result.error();
        }
        return base;
    }

    private static String normalizeSeverity(String severity) {
        if ("critical".equals(severity) || "warning".equals(severity) || "info".equals(severity)) {
            return severity;
        }
        return "warning";
    }

    private static int daysToThreshold(double days, int warn, int crit) {
        return days <= crit ? crit : warn;
    }

    private static boolean sevMoreSevere(String a, String b) {
        return severityRank(a) > severityRank(b);
    }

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
