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
import java.util.function.Predicate;

/**
 * 拨测调度器：每秒唤醒，按每个任务独立的 interval 决定是否执行。
 *
 * <p>与 Go 版一致：新任务或 interval 修改后立即执行一次；连续失败达到
 * {@code failThreshold} 才触发故障告警，恢复时立即发恢复告警。</p>
 */
public class DialScheduler {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(DialScheduler.class);
    /** 调度间隔（毫秒）。 */
    private static final long TICK_MS = 1_000;

    /** 单任务执行器抽象，便于测试注入。 */
    @FunctionalInterface
    public interface DialRunner {
        /** 执行一次探测。 */
        DialResult run(DialTask task);
    }

    /** 任务存储。 */
    private final DialTaskStore store;
    /** 探测执行器。 */
    private final DialRunner runner;
    /** 指标写入回调。 */
    private final Consumer<List<Metric>> metricWriter;
    /** 并发保护锁。 */
    private final Object lock = new Object();

    /** 告警回调（可后置注入）。 */
    private volatile DialAlertSink sink;
    /** 模块关闭判定函数：命中 dialtest 或 monitoring 时跳过自动调度（手动执行不受影响）。 */
    private volatile Predicate<String> moduleGate;

    /** 下次执行时间（任务 ID -> 毫秒）。 */
    private final Map<String, Long> nextRun = new HashMap<>();
    /** 上次记录的探测间隔（检测 interval 变更）。 */
    private final Map<String, Long> interval = new HashMap<>();
    /** 已知任务（检测删除）。 */
    private final Map<String, DialTask> known = new HashMap<>();
    /** 连续失败计数。 */
    private final Map<String, Integer> failCount = new HashMap<>();
    /** 是否已触发故障告警。 */
    private final Map<String, Boolean> firedDown = new HashMap<>();

    /** 创建 DialScheduler 实例，接收DialTaskStore、Consumer<List<Metric>>。 */
    public DialScheduler(DialTaskStore store, Consumer<List<Metric>> metricWriter) {
        this(store, new DialExecutor()::run, metricWriter);
    }

    /** 创建 DialScheduler 实例，接收DialTaskStore、DialRunner、Consumer<List<Metric>>。 */
    public DialScheduler(DialTaskStore store, DialRunner runner, Consumer<List<Metric>> metricWriter) {
        this.store = store;
        this.runner = runner;
        this.metricWriter = metricWriter;
    }

    /** 注入告警回调。 */
    public void setSink(DialAlertSink sink) {
        synchronized (lock) {
            this.sink = sink;
        }
    }

    /** 读取告警回调。 */
    private DialAlertSink sink() {
        synchronized (lock) {
            return sink;
        }
    }

    /** 注入模块关闭判定函数。 */
    public void setModuleGate(Predicate<String> gate) {
        this.moduleGate = gate;
    }

    /** 定时唤醒入口：拨测页面或其所属监控域关闭时跳过自动调度。 */
    @Scheduled(fixedDelay = TICK_MS, initialDelay = TICK_MS)
    public void tick() {
        if (moduleDisabled()) {
            return;
        }
        runDue(System.currentTimeMillis());
    }

    /** 判断 dialtest 或 monitoring 模块是否被关闭。 */
    private boolean moduleDisabled() {
        Predicate<String> gate = moduleGate;
        return gate != null && (gate.test("dialtest") || gate.test("monitoring"));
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

    /** 连续失败防抖告警判定：达到阈值才发故障告警，恢复时发恢复告警并清理残留。 */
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
                LOG.info("拨测连续失败达到阈值，触发故障告警 task={} failCount={} threshold={} latency={}ms error={}",
                        task.name(), fc, threshold, result.latency(), result.error());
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

    /** 计算任务探测间隔（毫秒）。 */
    private static long taskInterval(DialTask task) {
        int seconds = task.interval() <= 0 ? DialTask.DEFAULT_INTERVAL_SECONDS : task.interval();
        return seconds * 1000L;
    }

    /** 持有锁时清理任务调度状态。 */
    private void clearStateLocked(String id) {
        nextRun.remove(id);
        interval.remove(id);
        failCount.remove(id);
        firedDown.remove(id);
    }
}
