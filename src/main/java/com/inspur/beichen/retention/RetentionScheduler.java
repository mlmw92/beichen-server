package com.inspur.beichen.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.function.LongSupplier;

/**
 * 数据保留自动清理调度：启动时先执行一次（启用时），之后每分钟检查是否到达配置的
 * intervalHours 周期；配置修改后下一轮即按新周期生效。
 */
@Component
public class RetentionScheduler {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(RetentionScheduler.class);
    /** 检查间隔（毫秒）。 */
    private static final long TICK_MS = 60_000L;

    /** 数据保留管理器。 */
    private final RetentionManager manager;
    /** 时钟源。 */
    private final LongSupplier clock;
    /** 下一次自动清理时间（毫秒时间戳）。 */
    private volatile long nextRunAt;

    /** 注入管理器，使用系统时钟。 */
    @Autowired
    public RetentionScheduler(RetentionManager manager) {
        this(manager, System::currentTimeMillis);
    }

    /** 指定时钟源构造（测试用）。 */
    public RetentionScheduler(RetentionManager manager, LongSupplier clock) {
        this.manager = manager;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 应用就绪：启用时立即清理一次，并按当前周期安排下次执行时间。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        long now = clock.getAsLong();
        RetentionConfig cfg = manager.getConfig();
        nextRunAt = now + intervalMs(cfg);
        if (!cfg.enabled) {
            return;
        }
        runCleanup();
    }

    /** 定时检查：到达周期时按当前配置决定是否清理，并重新安排下次执行时间。 */
    @Scheduled(fixedDelay = TICK_MS, initialDelay = TICK_MS)
    public void tick() {
        long now = clock.getAsLong();
        if (now < nextRunAt) {
            return;
        }
        RetentionConfig cfg = manager.getConfig();
        nextRunAt = now + intervalMs(cfg);
        if (!cfg.enabled) {
            return;
        }
        runCleanup();
    }

    /** 执行一次清理，异常只记日志不影响后续周期。 */
    private void runCleanup() {
        try {
            RetentionManager.CleanupResult res = manager.cleanupNow();
            LOG.info("数据保留清理完成: acksRemoved={}, reportFiles={}, reportHistory={}, auditRemoved={}, freedBytes={}",
                    res.acksRemoved, res.reportFilesRemoved, res.reportHistoryRemoved,
                    res.auditRemoved, res.freedBytes);
        } catch (RuntimeException e) {
            LOG.warn("数据保留自动清理失败", e);
        }
    }

    /** 把配置周期换算为毫秒（归一化保证 >= 1 小时）。 */
    private static long intervalMs(RetentionConfig cfg) {
        int hours = Math.max(1, cfg.intervalHours);
        return hours * 3_600_000L;
    }
}
