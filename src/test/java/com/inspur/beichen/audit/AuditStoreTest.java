package com.inspur.beichen.audit;

import com.inspur.beichen.TestDb;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AuditStoreTest {

    private static final byte[] KEY = key();

    @Test
    void digestMatchesGoChainFixture() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        jdbc.update("INSERT INTO audit_chain(id, seq, hash, key_fingerprint, updated_ms) VALUES(1, 6, 'prev-hash', ?, 0)",
                fingerprint(KEY));
        AuditEvent e = new AuditEvent();
        e.time = Instant.ofEpochMilli(1765584000000L);
        e.user = "admin";
        e.method = "POST";
        e.path = "/api/v1/ops/tasks";
        e.status = 201;
        e.remoteIP = "10.0.0.8";
        e.sourceLocation = "中国/北京";
        e.succeeded = true;
        e.category = "ops";
        e.action = "create:svc.status";
        e.detail = "节点 web-01 下发动作 svc.status（任务 42）";
        e.requestId = "req-1";

        store.record(e);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT seq, prev_hash, hash FROM audit_events WHERE request_id='req-1'");
        assertEquals(7L, ((Number) row.get("seq")).longValue());
        assertEquals("prev-hash", row.get("prev_hash"));
        assertEquals("8a9fc2edbe21f603b2d39c13d2086a926c1915d95e61785605f68e92361549f8", row.get("hash"));
    }

    @Test
    void chainsEventsAndVerifies() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(event("a", "ops", "create"));
        store.record(event("b", "auth", "login"));
        store.record(event("c", "assets", "update"));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT seq, prev_hash, hash FROM audit_events ORDER BY seq");
        assertEquals(3, rows.size());
        String prev = "";
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(i + 1, ((Number) rows.get(i).get("seq")).intValue());
            assertEquals(prev, rows.get(i).get("prev_hash"));
            prev = (String) rows.get(i).get("hash");
        }
        Map<String, Object> head = jdbc.queryForMap("SELECT seq, hash FROM audit_chain WHERE id=1");
        assertEquals(3L, ((Number) head.get("seq")).longValue());
        assertEquals(prev, head.get("hash"));

        AuditStore.VerifyReport report = store.verify();
        assertTrue(report.ok());
        assertEquals(3, report.total());
        assertEquals(3, report.chained());
        assertEquals(0, report.broken());
        assertEquals(0, report.keyMismatch());
    }

    @Test
    void detectsTamperedEvent() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(event("a", "ops", "create"));
        store.record(event("b", "ops", "cancel"));
        jdbc.update("UPDATE audit_events SET detail='被改过' WHERE seq=2");

        AuditStore.VerifyReport report = store.verify();

        assertFalse(report.ok());
        assertTrue(report.broken() > 0);
        assertTrue(report.problems().stream().anyMatch(p -> p.contains("seq=2")));
    }

    @Test
    void reportsKeyMismatchSeparatelyFromTampering() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore writer = new AuditStore(jdbc, KEY, fingerprint(KEY));
        writer.record(event("a", "ops", "create"));

        byte[] other = new byte[32];
        other[0] = 99;
        AuditStore reader = new AuditStore(jdbc, other, fingerprint(other));
        AuditStore.VerifyReport report = reader.verify();

        assertFalse(report.ok());
        assertEquals(1, report.keyMismatch());
        assertEquals(0, report.broken());
    }

    @Test
    void writesUnchainedWhenNoKeyConfigured() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, null, "");

        store.record(event("a", "ops", "create"));

        Map<String, Object> row = jdbc.queryForMap("SELECT seq, hash FROM audit_events");
        assertEquals(0L, ((Number) row.get("seq")).longValue());
        assertEquals("", row.get("hash"));
    }

    @Test
    void pruneDeletesOldRowsAndKeepsChainVerifiable() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(eventAt(1000, "old", "ops", "create"));
        store.record(eventAt(2000, "mid", "ops", "update"));
        store.record(eventAt(3000, "new", "ops", "delete"));

        assertEquals(0, store.prune(0), "非正截止时间不执行清理");
        assertEquals(1, store.prune(2000));
        assertEquals(2, store.count(null, null));
        Map<String, Object> seg = jdbc.queryForMap("SELECT * FROM audit_pruned");
        assertEquals(1L, ((Number) seg.get("from_seq")).longValue());
        assertEquals(1L, ((Number) seg.get("to_seq")).longValue());
        assertEquals(1, ((Number) seg.get("rows")).intValue());

        AuditStore.VerifyReport afterTimePrune = store.verify();
        assertTrue(afterTimePrune.ok(), afterTimePrune.problems().toString());
        assertEquals(2, afterTimePrune.total());
        assertEquals(0, afterTimePrune.broken());

        assertEquals(1, store.pruneRows(1), "条数兜底裁剪掉较早的 seq");
        AuditStore.VerifyReport afterRowsPrune = store.verify();
        assertTrue(afterRowsPrune.ok(), afterRowsPrune.problems().toString());
        assertEquals(1, afterRowsPrune.total());
        assertEquals("new", jdbc.queryForObject("SELECT request_id FROM audit_events", String.class));
    }

    @Test
    void pruneWithoutKeyDeletesDirectly() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, null, "");
        store.record(eventAt(1000, "old", "ops", "create"));
        store.record(eventAt(3000, "new", "ops", "update"));

        assertEquals(1, store.prune(2000));

        assertEquals(1, store.count(null, null));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit_pruned", Integer.class));
        assertTrue(store.verify().ok());
    }

    @Test
    void verifyDetectsTamperedPrunedSegment() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(eventAt(1000, "old", "ops", "create"));
        store.record(eventAt(3000, "new", "ops", "update"));
        store.prune(2000);
        jdbc.update("UPDATE audit_pruned SET head_hash = 'tampered'");

        AuditStore.VerifyReport report = store.verify();

        assertFalse(report.ok());
        assertTrue(report.broken() > 0);
        assertTrue(report.problems().stream().anyMatch(p -> p.contains("裁剪记录")));
    }

    @Test
    void verifyReportsStructuredBreaksForMissingHistory() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(event("a", "ops", "create"));
        store.record(event("b", "ops", "update"));
        store.record(event("c", "ops", "delete"));
        jdbc.update("DELETE FROM audit_events WHERE seq=2");

        AuditStore.VerifyReport report = store.verify();

        assertFalse(report.ok());
        assertEquals(1, report.verifiedFrom());
        assertEquals(3, report.verifiedTo());
        assertEquals(2, report.chained());
        assertEquals(1, report.breaks().size());
        AuditStore.VerifyBreak b = report.breaks().get(0);
        assertEquals(3, b.seq());
        assertEquals("unattributable-gap", b.reason());
        assertTrue(b.detail().contains("2"), b.detail());
    }

    @Test
    void verifyReportsHashMismatchReasonAndPrunedSegments() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        AuditStore store = new AuditStore(jdbc, KEY, fingerprint(KEY));
        store.record(eventAt(1000, "old", "ops", "create"));
        store.record(eventAt(2000, "mid", "ops", "update"));
        store.record(eventAt(3000, "new", "ops", "delete"));
        store.prune(2000);

        AuditStore.VerifyReport afterPrune = store.verify();
        assertTrue(afterPrune.ok(), afterPrune.problems().toString());
        assertEquals(1, afterPrune.prunedSegments().size());
        assertEquals(1, afterPrune.prunedSegments().get(0).from());
        assertEquals(1, afterPrune.prunedSegments().get(0).to());
        assertTrue(afterPrune.prunedSegments().get(0).macValid());

        jdbc.update("UPDATE audit_events SET detail='tampered' WHERE seq=2");
        AuditStore.VerifyReport tampered = store.verify();
        assertFalse(tampered.ok());
        assertTrue(tampered.breaks().stream().anyMatch(b -> b.seq() == 2 && "hash-mismatch".equals(b.reason())));
    }

    private static AuditEvent eventAt(long timeMs, String id, String category, String action) {
        AuditEvent e = event(id, category, action);
        e.time = Instant.ofEpochMilli(timeMs);
        return e;
    }

    private static AuditEvent event(String id, String category, String action) {
        AuditEvent e = new AuditEvent();
        e.time = Instant.ofEpochMilli(1765584000000L);
        e.user = "admin";
        e.method = "POST";
        e.path = "/api/v1/test";
        e.status = 200;
        e.remoteIP = "127.0.0.1";
        e.succeeded = true;
        e.category = category;
        e.action = action;
        e.detail = id;
        e.requestId = id;
        return e;
    }

    private static byte[] key() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        return key;
    }

    private static String fingerprint(byte[] key) {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(key);
            return HexFormat.of().formatHex(sum).substring(0, 8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
