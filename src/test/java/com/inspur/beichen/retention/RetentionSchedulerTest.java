package com.inspur.beichen.retention;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 数据保留调度：启动清理一次，之后按 intervalHours 周期执行且受 enabled 控制。 */
class RetentionSchedulerTest {

    @Test
    void runsOnStartupAndThenAtConfiguredInterval() {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        AtomicInteger runs = new AtomicInteger();
        RetentionManager manager = new CountingManager(clock, runs);
        RetentionScheduler scheduler = new RetentionScheduler(manager, clock::get);

        scheduler.onReady();
        assertEquals(1, runs.get(), "启动时应先执行一次清理");

        clock.addAndGet(3_600_000L);
        scheduler.tick();
        assertEquals(1, runs.get(), "未到周期不重复清理");

        clock.addAndGet(23 * 3_600_000L);
        scheduler.tick();
        assertEquals(2, runs.get(), "满 24 小时后再清理一次");

        RetentionConfig disabled = manager.getConfig();
        disabled.enabled = false;
        manager.save(disabled);
        clock.addAndGet(24 * 3_600_000L);
        scheduler.tick();
        assertEquals(2, runs.get(), "关闭自动清理后跳过周期清理");
    }

    private static class CountingManager extends RetentionManager {
        private final AtomicInteger runs;

        CountingManager(AtomicLong clock, AtomicInteger runs) {
            super(new ConfigDocumentStore(TestDb.newJdbc()), null, null, null, null,
                    "", "", clock::get);
            this.runs = runs;
        }

        @Override
        public CleanupResult cleanupNow() {
            runs.incrementAndGet();
            return new CleanupResult();
        }
    }
}
