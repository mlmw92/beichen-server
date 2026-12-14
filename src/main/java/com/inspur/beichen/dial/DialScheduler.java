package com.inspur.beichen.dial;

import com.inspur.beichen.ingest.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 拨测调度器：每秒唤醒，按每个任务独立的 interval 决定是否执行。
 *
 * <p>与 Go 版一致：新任务或 interval 修改后立即执行一次；连续失败达到
 * {@code failThreshold} 才触发故障告警，恢复时立即发恢复告警。</p>
 */
public class DialScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(DialScheduler.class);
    private static final long TICK_MS = 1_000;

    @FunctionalInterface
    public interface DialRunner {
        DialResult run(DialTask task);
    }

    private final DialTaskStore store;
    private final DialRunner runner;
    private final Consumer<List<Metric>> metricWriter;
    private final Object lock = new Object();

    private volatile DialAlertSink sink;

    private final Map<String, Long> nextRun = new HashMap<>();
    private final Map<String, Long> interval = new HashMap<>();
    private final Map<String, DialTask> known = new HashMap<>();
    private final Map<String, Integer> failCount = new HashMap<>();
    private final Map<String, Boolean> firedDown = new HashMap<>();

    public DialScheduler(DialTaskStore store, Consumer<List<Metric>> metricWriter) {
        this(store, new DialExecutor()::run, metricWriter);
    }

    public DialScheduler(DialTaskStore store, DialRunner runner, Consumer<List<Metric>> metricWriter) {
        this.store = store;
        this.runner = runner;
        this.metricWriter = metricWriter;
    }

    public void setSink(DialAlertSink sink) {
        synchronized (lock) {
            this.sink = sink;
        }
    }

    private DialAlertSink sink() {
        synchronized (lock) {
            return sink;
        }
    }

    @Scheduled(fixedDelay = TICK_MS, initialDelay = TICK_MS)
    public void tick() {
        runDue(System.currentTimeMillis());
    }

    /** 执行指定时刻到期的任务；时间参数独立便于验证。 */
    public void runDue(long nowMillis) {
        List<DialTask> tasks = store.list();
        DialAlertSink currentSink = sink();
        if (currentSink != null) {
            try {
                currentSink.reconcileTasks(tasks);
            } catch (RuntimeException e) {
                LOG.warn("拨测任务告警对账失败", e);
            }
        }

        List<DialTask> due = new ArrayList<>();
        synchronized (lock) {
            Set<String> ids = new HashSet<>();
            for (DialTask task : tasks) {
                ids.add(task.id());
                if (!task.enabled()) {
                    clearStateLocked(task.id());
                    known.put(task.id(), task);
                    continue;
                }
                long taskInterval = taskInterval(task);
                Long oldInterval = interval.get(task.id());
                Long next = nextRun.get(task.id());
                if (oldInterval == null || oldInterval != taskInterval || next == null
                        || nowMillis >= next) {
                    due.add(task);
                    nextRun.put(task.id(), nowMillis + taskInterval);
                }
                interval.put(task.id(), taskInterval);
                known.put(task.id(), task);
            }
            List<String> removed = new ArrayList<>();
            for (String id : known.keySet()) {
                if (!ids.contains(id)) {
                    removed.add(id);
                }
            }
            for (String id : removed) {
                clearStateLocked(id);
                known.remove(id);
            }
        }

        if (due.isEmpty()) {
            return;
        }
        List<Metric> metrics = new ArrayList<>();
        for (DialTask task : due) {
            DialResult result = runner.run(task);
            metrics.addAll(DialExecutor.resultToMetrics(result, task, nowMillis));
            store.recordResult(result);
            DialAlertSink s = sink();
            if (s != null) {
                evaluateAlert(task, result, s);
                if (DialTask.TYPE_HTTPS.equals(task.type()) && result.certNotAfter() > 0) {
                    s.emitCertAlert(task, result);
                }
            }
        }
        if (!metrics.isEmpty() && metricWriter != null) {
            try {
                metricWriter.accept(metrics);
            } catch (RuntimeException e) {
                LOG.warn("拨测结果写入失败: count={}", metrics.size(), e);
            }
        }
    }

    private void evaluateAlert(DialTask task, DialResult result, DialAlertSink s) {
        int threshold = task.effectiveFailThreshold();
        if (!result.up()) {
            int fc;
            boolean fired;
            synchronized (lock) {
                fc = failCount.merge(task.id(), 1, Integer::sum);
                fired = Boolean.TRUE.equals(firedDown.get(task.id()));
            }
            if (fc >= threshold && !fired) {
                synchronized (lock) {
                    firedDown.put(task.id(), true);
                }
                LOG.info("拨测连续失败达到阈值，触发故障告警 task={} failCount={} threshold={}",
                        task.name(), fc, threshold);
                s.emitDialAlert(task, result, false);
            }
            return;
        }
        boolean wasFired;
        synchronized (lock) {
            failCount.put(task.id(), 0);
            wasFired = Boolean.TRUE.equals(firedDown.get(task.id()));
            firedDown.put(task.id(), false);
        }
        if (wasFired) {
            s.emitDialAlert(task, result, true);
        } else {
            s.reconcileSuccess(task, result);
        }
    }

    private static long taskInterval(DialTask task) {
        int seconds = task.interval() <= 0 ? DialTask.DEFAULT_INTERVAL_SECONDS : task.interval();
        return seconds * 1000L;
    }

    private void clearStateLocked(String id) {
        nextRun.remove(id);
        interval.remove(id);
        failCount.remove(id);
        firedDown.remove(id);
    }
}
