package com.inspur.beichen.retention;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.report.ReportGenerator;
import com.inspur.beichen.security.SecurityStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 数据保留策略：配置加载/保存、状态汇总、清理与 TSDB 参数探测。 */
class RetentionManagerTest {

    private static final byte[] KEY = key();

    @TempDir
    Path tmp;

    private static byte[] key() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        return key;
    }

    private static String fp() {
        return "testfp";
    }

    private static long minusDays(long nowMs, int days) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
                .minusDays(days).toInstant().toEpochMilli();
    }

    private static AuditEvent auditEvent(long timeMs, String id) {
        AuditEvent e = new AuditEvent();
        e.time = Instant.ofEpochMilli(timeMs);
        e.user = "admin";
        e.method = "POST";
        e.path = "/api/v1/test";
        e.status = 200;
        e.remoteIP = "127.0.0.1";
        e.succeeded = true;
        e.category = "ops";
        e.action = "create";
        e.detail = id;
        e.requestId = id;
        return e;
    }

    @Test
    void initializesDefaultConfigDocumentAndReloads() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);

        RetentionManager manager = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);

        RetentionConfig cfg = manager.getConfig();
        assertTrue(cfg.enabled);
        assertEquals(90, cfg.acksDays);
        assertEquals(180, cfg.reportsDays);
        assertEquals(180, cfg.auditDays);
        assertEquals(7, cfg.logsDays);
        assertEquals(24, cfg.intervalHours);
        assertTrue(docs.exists("retention"), "首次运行应落盘默认策略");

        RetentionManager reloaded = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);
        assertEquals(90, reloaded.getConfig().acksDays);
    }

    @Test
    void loadsPartialYamlFromDefaultsAndNormalizes() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, "retention", null, "yaml");
        persister.save(("enabled: false\nacksDays: 0\nreportsDays: -5\nintervalHours: 0\n")
                .getBytes(StandardCharsets.UTF_8), "test");

        RetentionManager manager = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);

        RetentionConfig cfg = manager.getConfig();
        assertFalse(cfg.enabled);
        assertEquals(0, cfg.acksDays, "显式写 0 表示不清理该类");
        assertEquals(0, cfg.reportsDays, "负数夹到 0");
        assertEquals(180, cfg.auditDays, "缺失字段从默认值起解，不能变成 0");
        assertEquals(7, cfg.logsDays);
        assertEquals(24, cfg.intervalHours, "周期小于 1 回退默认 24");
    }

    @Test
    void saveNormalizesAndPersistsForReload() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        RetentionManager manager = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);

        RetentionConfig cfg = new RetentionConfig();
        cfg.enabled = false;
        cfg.acksDays = -3;
        cfg.reportsDays = 30;
        cfg.auditDays = 0;
        cfg.logsDays = -1;
        cfg.intervalHours = 0;
        manager.save(cfg);

        RetentionConfig saved = manager.getConfig();
        assertFalse(saved.enabled);
        assertEquals(0, saved.acksDays);
        assertEquals(30, saved.reportsDays);
        assertEquals(0, saved.auditDays);
        assertEquals(0, saved.logsDays);
        assertEquals(24, saved.intervalHours);

        // 返回的是副本，外部修改不能影响管理器内部状态
        saved.acksDays = 999;
        assertEquals(0, manager.getConfig().acksDays);

        RetentionManager reloaded = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);
        assertEquals(30, reloaded.getConfig().reportsDays);
        assertFalse(reloaded.getConfig().enabled);
        assertEquals(24, reloaded.getConfig().intervalHours);
    }

    @Test
    void statusSummarizesSourcesAndProbesTsdbFlags() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/flags", exchange -> {
            byte[] body = ("-httpListenAddr=\":8428\"\n-retentionPeriod=\"3\"\n-maxSeries=0\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            JdbcTemplate jdbc = TestDb.newJdbc();
            ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
            AckStore acks = new AckStore(jdbc);
            acks.ack("r", "h", "i", 1, "ops", "", "");
            jdbc.update("UPDATE alert_acks SET time_ms = ?", 1_700_000_000_000L);
            ReportGenerator reports = new ReportGenerator(null, null, null, tmp.resolve("reports"));
            AuditStore audit = new AuditStore(jdbc, KEY, fp());
            audit.record(auditEvent(1_700_000_000_000L, "a"));
            SecurityStore security = new SecurityStore(docs);
            String addr = "http://127.0.0.1:" + server.getAddress().getPort();
            RetentionManager manager = new RetentionManager(docs, acks, reports, audit, security,
                    addr, "victorialogs", System::currentTimeMillis);

            RetentionManager.Status status = manager.status();

            assertEquals(90, status.config.acksDays);
            assertEquals(1, status.acks.total);
            assertEquals(1, status.acks.handled);
            assertEquals(1_700_000_000_000L, status.acks.oldest);
            assertEquals(0, status.reports.files);
            assertEquals(0, status.reports.bytes);
            assertEquals(0, status.logs.files);
            assertEquals(0, status.logs.bytes);
            assertEquals(1, status.audit.count);
            assertEquals(AuditStore.MAX_ROWS, status.audit.cap);
            assertEquals(0, status.security.count);
            assertEquals(SecurityStore.MAX_EVENTS, status.security.cap);
            assertEquals(addr, status.tsdb.addr);
            assertEquals("-retentionPeriod=3", status.tsdb.setting);
            assertNull(status.tsdb.error);
            assertEquals("victorialogs", status.logsBackend);
            assertNull(status.lastCleanup);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void statusReportsTsdbProbeErrors() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        RetentionManager manager = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis);

        RetentionManager.Status status = manager.status();

        assertEquals("", status.tsdb.addr);
        assertEquals("未配置时序库地址", status.tsdb.error);
        assertNull(status.tsdb.setting);
        assertNull(status.logsBackend);
    }

    @Test
    void cleanupRemovesExpiredDataAndReportsLastCleanup() throws Exception {
        long now = 1_800_000_000_000L;
        long old = now - 200L * 86_400_000L;
        long recent = now - 10L * 86_400_000L;
        AtomicLong clock = new AtomicLong(now);

        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        AckStore acks = new AckStore(jdbc);

        acks.ack("r-old-handled", "h", "i", 1, "ops", "", "");
        jdbc.update("UPDATE alert_acks SET time_ms = ? WHERE ack_key = ?",
                old, AckStore.key("r-old-handled", "h", "i", 1));
        acks.reopen("r-old-pending", "h", "i", 2, "ops");
        jdbc.update("UPDATE alert_acks SET time_ms = ? WHERE ack_key = ?",
                old, AckStore.key("r-old-pending", "h", "i", 2));
        acks.ack("r-new-handled", "h", "i", 3, "ops", "", "");
        jdbc.update("UPDATE alert_acks SET time_ms = ? WHERE ack_key = ?",
                recent, AckStore.key("r-new-handled", "h", "i", 3));

        AtomicLong genClock = new AtomicLong(old);
        Path reportDir = tmp.resolve("reports");
        ReportGenerator reports = new ReportGenerator(null, null, null, reportDir, genClock::get);
        String oldId = reports.generate("daily");
        Path oldReport = reportDir.resolve(oldId + ".html");
        long oldBytes = Files.size(oldReport);
        Files.setLastModifiedTime(oldReport, FileTime.fromMillis(old));
        genClock.set(recent);
        String newId = reports.generate("daily");

        AuditStore audit = new AuditStore(jdbc, KEY, fp());
        audit.record(auditEvent(old, "old"));
        audit.record(auditEvent(recent, "new"));

        SecurityStore security = new SecurityStore(docs);
        RetentionManager manager = new RetentionManager(docs, acks, reports, audit, security,
                "", "", clock::get);

        RetentionManager.CleanupResult res = manager.cleanupNow();

        assertEquals(now, res.at);
        assertEquals(1, res.acksRemoved);
        assertEquals(minusDays(now, 90), res.acksCutoff);
        assertTrue(acks.get("r-old-handled", "h", "i", 1).isEmpty(), "超期已处置记录应删除");
        assertTrue(acks.get("r-old-pending", "h", "i", 2).isPresent(), "待处理记录必须保留");
        assertTrue(acks.get("r-new-handled", "h", "i", 3).isPresent());

        assertEquals(1, res.auditRemoved);
        assertEquals(minusDays(now, 180), res.auditCutoff);
        assertEquals(0, res.auditRowsRemoved);
        assertEquals(1, audit.count(null, null));
        assertTrue(audit.verify().ok(), "清理后审计链仍应校验通过");

        assertEquals(1, res.reportFilesRemoved);
        assertEquals(1, res.reportHistoryRemoved);
        assertEquals(minusDays(now, 180), res.reportsCutoff);
        assertEquals(oldBytes, res.freedBytes);
        assertFalse(Files.exists(oldReport));
        assertTrue(Files.exists(reportDir.resolve(newId + ".html")));
        assertEquals(1, reports.history().size());
        assertEquals(newId, reports.history().get(0).id);

        assertEquals(0, res.logDirsRemoved);
        assertEquals(0, res.logFilesRemoved);
        assertNull(res.skipped);
        assertNull(res.errors);

        RetentionManager.Status status = manager.status();
        assertNotNull(status.lastCleanup);
        assertEquals(now, status.lastCleanup.at);
        assertEquals(1, status.lastCleanup.acksRemoved);
        assertEquals(2, status.acks.total);
        assertEquals(1, status.acks.handled);
        assertEquals(1, status.reports.files);
    }

    @Test
    void cleanupSkippedWhenAllDaysZeroWithExternalLogs() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        AckStore acks = new AckStore(jdbc);
        RetentionManager manager = new RetentionManager(docs, acks, null, null, null,
                "", "victorialogs", () -> 1_800_000_000_000L);
        RetentionConfig cfg = new RetentionConfig();
        cfg.enabled = true;
        cfg.acksDays = 0;
        cfg.reportsDays = 0;
        cfg.auditDays = 0;
        cfg.logsDays = 0;
        cfg.intervalHours = 24;
        manager.save(cfg);

        RetentionManager.CleanupResult res = manager.cleanupNow();

        assertEquals("集中日志由外部后端（victorialogs）负责保留与容量，平台不执行日志清理", res.skipped);
        assertEquals(0, res.acksRemoved);
        assertEquals(1_800_000_000_000L, res.at);
    }

    @Test
    void cleanupSkippedWhenAllDaysZeroWithoutExternalLogs() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        AckStore acks = new AckStore(jdbc);
        RetentionManager manager = new RetentionManager(docs, acks, null, null, null,
                "", "", () -> 1_800_000_000_000L);
        RetentionConfig cfg = new RetentionConfig();
        cfg.enabled = true;
        cfg.acksDays = 0;
        cfg.reportsDays = 0;
        cfg.auditDays = 0;
        cfg.logsDays = 0;
        cfg.intervalHours = 24;
        manager.save(cfg);

        assertEquals("保留天数均为 0 或对应数据源未接入（无可清理内容）",
                manager.cleanupNow().skipped);
    }

    @Test
    void cleanupReportsPerSourceErrors() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        AuditStore failing = new AuditStore(jdbc, KEY, fp()) {
            @Override
            public int prune(long beforeMs) {
                throw new RuntimeException("boom");
            }

            @Override
            public int pruneRows(int max) {
                throw new RuntimeException("rows boom");
            }
        };
        RetentionManager manager = new RetentionManager(docs, null, null, failing, null,
                "", "", () -> 1_800_000_000_000L);

        RetentionManager.CleanupResult res = manager.cleanupNow();

        assertNotNull(res.errors);
        assertTrue(res.errors.contains("审计事件清理失败: boom"));
        assertTrue(res.errors.contains("审计条数裁剪失败: rows boom"));
        assertEquals(0, res.auditRemoved);
        assertEquals(0, res.auditRowsRemoved);
    }

    @Test
    void parseTsdbFlagLineHandlesQuotedAndBareValues() {
        assertArrayEquals(new String[]{"-retentionPeriod", "3"},
                RetentionManager.parseTsdbFlagLine("-retentionPeriod=\"3\""));
        assertArrayEquals(new String[]{"-maxSeries", "0"},
                RetentionManager.parseTsdbFlagLine("  -maxSeries=0  "));
        assertArrayEquals(new String[]{"-retentionFilter", "foo"},
                RetentionManager.parseTsdbFlagLine("-retentionFilter=foo"));
        assertNull(RetentionManager.parseTsdbFlagLine(""));
        assertNull(RetentionManager.parseTsdbFlagLine("not-a-flag"));
        assertNull(RetentionManager.parseTsdbFlagLine("-=1"));
        assertNull(RetentionManager.parseTsdbFlagLine("-noequals"));
    }

    @Test
    void probeTsdbRetentionReportsErrors() throws Exception {
        assertEquals("未配置时序库地址", assertThrows(IllegalStateException.class,
                () -> RetentionManager.probeTsdbRetention("  ")).getMessage());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nofilter/flags", exchange -> {
            byte[] body = "-httpListenAddr=\":8428\"\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/error/flags", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.createContext("/filter/flags", exchange -> {
            byte[] body = "-retentionFilter=\"env=prod\"\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals("-retentionFilter=env=prod",
                    RetentionManager.probeTsdbRetention(base + "/filter"));
            IllegalStateException missing = assertThrows(IllegalStateException.class,
                    () -> RetentionManager.probeTsdbRetention(base + "/nofilter"));
            assertEquals("时序库未显式暴露保留参数，当前保留期由其后端默认值决定", missing.getMessage());
            IllegalStateException http = assertThrows(IllegalStateException.class,
                    () -> RetentionManager.probeTsdbRetention(base + "/error"));
            assertEquals("时序库返回 HTTP 500", http.getMessage());
        } finally {
            server.stop(0);
        }
    }
}
