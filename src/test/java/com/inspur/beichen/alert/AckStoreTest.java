package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** 告警处置存储：认领/指派/关闭/重开/评论，按 rule|host|instance|startsAt 去重。 */
class AckStoreTest {

    private JdbcTemplate jdbc;
    private AckStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        store = new AckStore(jdbc);
    }

    @Test
    void ackAssignsActorAndSetsStatus() {
        AckInfo ack = store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "", "");

        assertEquals("ack", ack.status);
        assertEquals("ops1", ack.assignee);
        assertEquals("ops1", ack.user);
        assertTrue(ack.ackTime > 0);
        assertTrue(ack.time > 0);
        assertTrue(store.isHandled("CPU 高", "n1", "cpu_usage", 1000));
    }

    @Test
    void ackCanAssignSomeoneElseAndAppendComment() {
        AckInfo ack = store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "ops2", "我先看");

        assertEquals("ops2", ack.assignee);
        assertEquals(1, ack.comments.size());
        assertEquals("ops1", ack.comments.get(0).user());
        assertEquals("我先看", ack.comments.get(0).text());
    }

    @Test
    void closeRecordsReasonAndReAckClearsCloseInfo() {
        store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "", "");
        AckInfo closed = store.close("CPU 高", "n1", "cpu_usage", 1000, "ops1", "误报");

        assertEquals("closed", closed.status);
        assertEquals("误报", closed.closeReason);
        assertTrue(closed.closeTime > 0);

        AckInfo reopened = store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops2", "", "");
        assertEquals("ack", reopened.status);
        assertEquals("ops2", reopened.assignee);
        assertEquals("", reopened.closeReason);
        assertEquals(0, reopened.closeTime);
    }

    @Test
    void reopenReturnsToPendingAndKeepsComments() {
        store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "", "已处理");
        store.close("CPU 高", "n1", "cpu_usage", 1000, "ops1", "完成");
        AckInfo reopened = store.reopen("CPU 高", "n1", "cpu_usage", 1000, "ops1");

        assertEquals("pending", reopened.status);
        assertEquals("", reopened.assignee);
        assertEquals("", reopened.closeReason);
        assertEquals(0, reopened.closeTime);
        assertEquals(1, reopened.comments.size());
        assertFalse(store.isHandled("CPU 高", "n1", "cpu_usage", 1000));
    }

    @Test
    void commentRejectsEmptyAndKeepsLatestFifty() {
        assertThrows(AckStore.EmptyCommentException.class,
                () -> store.comment("CPU 高", "n1", "cpu_usage", 1000, "ops1", "   "));

        for (int i = 0; i < 55; i++) {
            store.comment("CPU 高", "n1", "cpu_usage", 1000, "ops1", "c" + i);
        }
        AckInfo info = store.get("CPU 高", "n1", "cpu_usage", 1000).orElseThrow();
        assertEquals(50, info.comments.size());
        assertEquals("c54", info.comments.get(49).text());
    }

    @Test
    void recordsAreKeyedByRuleHostInstanceAndStartsAt() {
        store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "", "");
        store.ack("CPU 高", "n1", "cpu_usage", 2000, "ops1", "", "");
        store.ack("CPU 高", "n2", "cpu_usage", 1000, "ops1", "", "");

        assertEquals(3, store.map().size());
        assertEquals(AckStore.key("CPU 高", "n1", "cpu_usage", 2000),
                store.map().keySet().stream().filter(k -> k.contains("|2000")).findFirst().orElseThrow());
    }

    @Test
    void persistsAcrossStoreInstances() {
        store.ack("CPU 高", "n1", "cpu_usage", 1000, "ops1", "ops2", "持久化");

        AckStore reloaded = new AckStore(jdbc);
        AckInfo info = reloaded.get("CPU 高", "n1", "cpu_usage", 1000).orElseThrow();
        assertEquals("ack", info.status);
        assertEquals("ops2", info.assignee);
        assertEquals(1, info.comments.size());
    }

    @Test
    void statsCountsTotalHandledAndOldest() {
        store.ack("r1", "h", "i", 1, "ops", "", "");
        jdbc.update("UPDATE alert_acks SET time_ms = 1000 WHERE ack_key = ?",
                AckStore.key("r1", "h", "i", 1));
        store.ack("r2", "h", "i", 2, "ops", "", "");
        store.close("r2", "h", "i", 2, "ops", "完成");
        jdbc.update("UPDATE alert_acks SET time_ms = 3000 WHERE ack_key = ?",
                AckStore.key("r2", "h", "i", 2));
        store.reopen("r3", "h", "i", 3, "ops");
        jdbc.update("UPDATE alert_acks SET time_ms = 2000 WHERE ack_key = ?",
                AckStore.key("r3", "h", "i", 3));

        AckStore.AckStats stats = store.stats();

        assertEquals(3, stats.total());
        assertEquals(2, stats.handled());
        assertEquals(1000L, stats.oldest());
        assertEquals(0, new AckStore(TestDb.newJdbc()).stats().oldest());
    }

    @Test
    void pruneHandledDeletesOnlyExpiredHandledRecords() {
        store.ack("old-handled", "h", "i", 1, "ops", "", "");
        jdbc.update("UPDATE alert_acks SET time_ms = 1000 WHERE ack_key = ?",
                AckStore.key("old-handled", "h", "i", 1));
        store.ack("new-handled", "h", "i", 2, "ops", "", "");
        jdbc.update("UPDATE alert_acks SET time_ms = 5000 WHERE ack_key = ?",
                AckStore.key("new-handled", "h", "i", 2));
        store.reopen("old-pending", "h", "i", 3, "ops");
        jdbc.update("UPDATE alert_acks SET time_ms = 500 WHERE ack_key = ?",
                AckStore.key("old-pending", "h", "i", 3));

        assertEquals(0, store.pruneHandled(0), "非正截止时间不执行清理");
        assertEquals(1, store.pruneHandled(2000));
        assertTrue(store.get("old-handled", "h", "i", 1).isEmpty());
        assertTrue(store.get("new-handled", "h", "i", 2).isPresent());
        assertTrue(store.get("old-pending", "h", "i", 3).isPresent(), "待处理记录不能被清理");
    }
}
