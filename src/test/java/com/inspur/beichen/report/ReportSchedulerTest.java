package com.inspur.beichen.report;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.inspect.ScopeSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** 报告周期化调度：规范化、持久化、失败可见、到点执行与范围收窄。 */
class ReportSchedulerTest {

    @TempDir
    Path tmp;

    private ReportGenerator generator() {
        return new ReportGenerator(null, null, null, tmp.resolve("reports"));
    }

    private ReportScheduler scheduler(ConfigDocumentStore docs, ReportGenerator gen, LongSupplierHolder holder) {
        return new ReportScheduler(gen, docs, null, holder::get);
    }

    private static class LongSupplierHolder {
        long now = 1_800_000_000_000L;

        long get() {
            return now;
        }
    }

    @Test
    void normalizesUnknownTypeAndInterval() {
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(new ConfigDocumentStore(TestDb.newJdbc()), generator(), holder);
        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "hourly";
        cfg.intervalHours = 99999;
        s.save(cfg);
        assertEquals("weekly", s.config().type);
        assertEquals(ReportScheduler.MAX_INTERVAL_HOURS, s.config().intervalHours);

        ReportScheduleConfig next = new ReportScheduleConfig();
        next.enabled = true;
        next.type = "daily";
        next.intervalHours = 0;
        s.save(next);
        assertEquals(ReportScheduler.DEFAULT_INTERVAL_HOURS, s.config().intervalHours);
    }

    @Test
    void persistsAcrossRestart() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "monthly";
        cfg.intervalHours = 12;
        s.save(cfg);

        ReportScheduler again = scheduler(docs, generator(), holder);
        assertTrue(again.config().enabled);
        assertEquals("monthly", again.config().type);
        assertEquals(12, again.config().intervalHours);
    }

    @Test
    void runNowRecordsFailureAndAdvancesLastRunAt() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        s.setGenerate(opts -> {
            throw new IllegalStateException("磁盘只读");
        });
        ReportScheduleRun run = s.runNow("tester", true);
        assertEquals("磁盘只读", run.error);
        assertTrue(run.manual);
        assertTrue(run.at > 0);
        ReportScheduleStatus st = s.status();
        assertNotNull(st.last);
        assertEquals("磁盘只读", st.last.error);
        assertEquals("磁盘只读", st.config.lastError);
        assertTrue(st.config.lastRunAt > 0);
    }

    @Test
    void tickRespectsEnabledAndInterval() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        s.setGenerate(opts -> "rpt-test");

        s.tick();
        assertNull(s.status().last, "未启用时不应生成");

        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "daily";
        cfg.intervalHours = 1;
        s.save(cfg);
        s.tick();
        assertNotNull(s.status().last);
        long first = s.config().lastRunAt;
        assertEquals(first, s.status().last.at);

        holder.now += 60_000;
        s.tick();
        assertEquals(first, s.config().lastRunAt, "未到间隔不应重复生成");

        holder.now += 2 * 3_600_000L;
        s.tick();
        assertTrue(s.config().lastRunAt > first, "超过间隔应再生成一次");
    }

    @Test
    void statusNextAtOnlyWhenEnabledAndSaveKeepsRunState() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        s.setGenerate(opts -> {
            lastActor = opts.actor;
            return "rpt-test";
        });
        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "daily";
        cfg.intervalHours = 6;
        s.save(cfg);

        ReportScheduleRun run = s.runNow("", false);
        assertEquals(run.at + 6 * 3_600_000L, s.status().nextAt);
        assertEquals("schedule", lastActor);

        ReportScheduleConfig off = new ReportScheduleConfig();
        off.enabled = false;
        off.type = "daily";
        off.intervalHours = 6;
        s.save(off);
        assertEquals(0, s.status().nextAt);
        assertNotNull(s.status().last);
        assertEquals(run.at, s.status().last.at);
    }

    private String lastActor;

    @Test
    void runStateSurvivesRestartAndDoesNotRerunImmediately() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        s.setGenerate(opts -> {
            lastActor = opts.actor;
            return "rpt-test";
        });
        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "daily";
        cfg.intervalHours = 24;
        s.save(cfg);
        ReportScheduleRun run = s.runNow("", false);

        ReportScheduler again = scheduler(docs, generator(), holder);
        again.setGenerate(opts -> "should-not-run");
        assertEquals(run.at, again.config().lastRunAt);
        holder.now += 60_000;
        again.tick();
        assertEquals(run.at, again.config().lastRunAt);
    }

    @Test
    void scopeNarrowsAndFailsClosed() {
        Map<String, ScopeResolution> byUser = Map.of(
                "admin", new ScopeResolution(ScopeSnapshot.all(), Map.of(ReportSections.LOGS, "缺少 logs:read 权限")),
                "narrow", new ScopeResolution(ScopeSnapshot.limitedNodes(java.util.List.of("web-01")), Map.of()),
                "other", new ScopeResolution(ScopeSnapshot.limitedNodes(java.util.List.of("web-02")), Map.of()));
        Function<String, Optional<ScopeResolution>> resolve = user -> Optional.ofNullable(byUser.get(user));
        AtomicReference<GenerateOptions> got = new AtomicReference<>();

        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = new ReportScheduler(generator(), docs, resolve, holder::get);
        s.setGenerate(opts -> {
            got.set(opts);
            return "rpt-test";
        });

        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "daily";
        cfg.intervalHours = 24;
        cfg.scope = ScopeSnapshot.all();
        cfg.savedBy = "admin";
        s.save(cfg);

        ReportScheduleRun run = s.runNow("", false);
        assertEquals("", run.error);
        assertEquals(ScopeSnapshot.MODE_ALL, got.get().scope.nodeMode);
        assertEquals("schedule", got.get().actor);
        assertEquals("缺少 logs:read 权限", got.get().skipped.get(ReportSections.LOGS));

        ReportScheduleConfig ghostCfg = new ReportScheduleConfig();
        ghostCfg.enabled = true;
        ghostCfg.type = "daily";
        ghostCfg.intervalHours = 24;
        ghostCfg.scope = ScopeSnapshot.all();
        ghostCfg.savedBy = "ghost";
        s.save(ghostCfg);
        long before = s.config().lastRunAt;
        holder.now += 1000;
        ReportScheduleRun ghost = s.runNow("", false);
        assertTrue(ghost.error.contains("已不存在"), ghost.error);
        assertTrue(ghost.reportId == null || ghost.reportId.isEmpty());
        assertTrue(s.config().lastRunAt > before, "失败也要推进 LastRunAt");

        ReportScheduleConfig narrowCfg = new ReportScheduleConfig();
        narrowCfg.enabled = true;
        narrowCfg.type = "daily";
        narrowCfg.intervalHours = 24;
        narrowCfg.scope = ScopeSnapshot.limitedNodes(java.util.List.of("web-01"));
        narrowCfg.savedBy = "narrow";
        s.save(narrowCfg);
        ReportScheduleRun empty = s.runNow("other", true);
        assertTrue(empty.error.contains("收窄为空"), empty.error);

        ReportScheduleConfig allCfg = new ReportScheduleConfig();
        allCfg.enabled = true;
        allCfg.type = "daily";
        allCfg.intervalHours = 24;
        allCfg.scope = ScopeSnapshot.all();
        allCfg.savedBy = "admin";
        s.save(allCfg);
        ReportScheduleRun manual = s.runNow("narrow", true);
        assertEquals("", manual.error);
        assertEquals(ScopeSnapshot.MODE_LIMITED, got.get().scope.nodeMode);
        assertEquals(java.util.List.of("web-01"), got.get().scope.nodes);
        assertEquals("narrow", got.get().actor);
    }

    @Test
    void noResolverUsesSavedScopeAndRejectsEmptyScope() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = new ReportScheduler(generator(), docs, null, holder::get);
        AtomicReference<GenerateOptions> got = new AtomicReference<>();
        s.setGenerate(opts -> {
            got.set(opts);
            return "id";
        });
        ReportScheduleConfig empty = new ReportScheduleConfig();
        empty.enabled = true;
        empty.type = "daily";
        empty.intervalHours = 24;
        empty.scope = ScopeSnapshot.limitedNodes(java.util.List.of());
        s.save(empty);
        ReportScheduleRun run = s.runNow("", false);
        assertTrue(run.error.contains("范围为空"), run.error);

        ReportScheduleConfig limited = new ReportScheduleConfig();
        limited.enabled = true;
        limited.type = "daily";
        limited.intervalHours = 24;
        limited.scope = ScopeSnapshot.limitedNodes(java.util.List.of("web-01"));
        s.save(limited);
        ReportScheduleRun ok = s.runNow("", false);
        assertEquals("", ok.error);
        assertEquals(java.util.List.of("web-01"), got.get().scope.nodes);
    }

    @Test
    void moduleGateSkipsAutomaticRunOnly() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        LongSupplierHolder holder = new LongSupplierHolder();
        ReportScheduler s = scheduler(docs, generator(), holder);
        s.setGenerate(opts -> "rpt-test");
        s.setModuleGate(key -> key.equals("report"));
        ReportScheduleConfig cfg = new ReportScheduleConfig();
        cfg.enabled = true;
        cfg.type = "daily";
        cfg.intervalHours = 1;
        s.save(cfg);
        s.tick();
        assertNull(s.status().last, "模块关闭时自动任务跳过");

        ReportScheduleRun manual = s.runNow("admin", true);
        assertEquals("", manual.error, "手动触发不受模块开关影响");
        assertEquals("rpt-test", manual.reportId);
    }
}
