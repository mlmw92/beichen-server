package com.inspur.beichen.selfmon;

import com.inspur.beichen.ingest.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 自监控指标周期上报：每 30 秒把当前快照写入时序库，使 {@code self_*} 指标可查询、可画趋势。
 *
 * <p>写入使用未包装的原始客户端，避免自监控写入自身被计入统计。</p>
 */
public class SelfMonitorReporter {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(SelfMonitorReporter.class);
    /** 默认上报周期（毫秒）。 */
    public static final long DEFAULT_INTERVAL_MS = 30_000L;

    /** 自监控收集器。 */
    private final SelfMonitor monitor;
    /** 指标写入函数（接收指标列表）。 */
    private final Consumer<List<Metric>> writer;
    /** 时钟源。 */
    private final LongSupplier clock;

    /** 使用系统时钟创建上报器。 */
    public SelfMonitorReporter(SelfMonitor monitor, Consumer<List<Metric>> writer) {
        this(monitor, writer, System::currentTimeMillis);
    }

    /** 指定时钟源创建上报器（测试用）。 */
    public SelfMonitorReporter(SelfMonitor monitor, Consumer<List<Metric>> writer, LongSupplier clock) {
        this.monitor = monitor;
        this.writer = writer;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 立即上报一次快照；写入失败时抛出异常由调用方处理。 */
    public void report() {
        writer.accept(monitor.metrics(clock.getAsLong()));
    }

    /** 定时上报入口：失败只记日志，不影响后续周期。 */
    @Scheduled(fixedDelay = DEFAULT_INTERVAL_MS, initialDelay = DEFAULT_INTERVAL_MS)
    public void scheduledReport() {
        try {
            report();
        } catch (RuntimeException e) {
            LOG.warn("自监控指标上报失败", e);
        }
    }
}
