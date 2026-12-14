package com.inspur.beichen.security;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 受控 fail2ban 入侵防御任务存储：状态机、TTL、裁剪与配置文档持久化。 */
class DefenseStoreTest {

    private static final String NAMESPACE = "defense_tasks";

    private static ConfigDocumentStore newDocs() {
        return new ConfigDocumentStore(TestDb.newJdbc());
    }

    private static DefenseCommand command(String id, String node, String type) {
        DefenseCommand c = new DefenseCommand();
        c.id = id;
        c.node = node;
        c.type = type;
        c.ignoreIPs = List.of("127.0.0.1", "::1", "10.0.0.9");
        return c;
    }

    @Test
    void createTakeAndLifecycleStateMachine() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(newDocs(), now::get);

        DefenseTask created = store.create(command("d1", "web-01", "enable"), "alice", "10.0.0.9");
        assertEquals("queued", created.state);
        assertEquals(now.get(), created.createdAt);
        assertEquals(now.get() + DefenseStore.TASK_TTL_MS, created.expiresAt);
        assertEquals("alice", created.operator);
        assertEquals("10.0.0.9", created.operatorIP);

        now.addAndGet(1000);
        DefenseCommand taken = store.take("web-01");
        assertNotNull(taken);
        assertEquals("d1", taken.id);
        assertEquals(List.of("127.0.0.1", "::1", "10.0.0.9"), taken.ignoreIPs);
        assertEquals("delivered", store.get("d1").state);
        assertEquals(now.get(), store.get("d1").deliveredAt);
        assertNull(store.take("web-01"), "同节点一次只下发一条");

        now.addAndGet(1000);
        store.markRunning("d1");
        assertEquals("running", store.get("d1").state);
        assertEquals(now.get(), store.get("d1").runningAt);

        DefenseCommandResult res = new DefenseCommandResult();
        res.commandId = "d1";
        res.state = "succeeded";
        res.message = "已启用";
        now.addAndGet(1000);
        store.updateResult(res);
        DefenseTask done = store.get("d1");
        assertEquals("succeeded", done.state);
        assertEquals("已启用", done.message);
        assertEquals(now.get(), done.doneAt);

        // 终态后回执不再改变状态
        res.state = "failed";
        store.updateResult(res);
        assertEquals("succeeded", store.get("d1").state, "幂等：终态不可回退");
    }

    @Test
    void takeExpiresOverdueTask() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(newDocs(), now::get);
        store.create(command("d1", "web-01", "status"), "alice", "");
        now.addAndGet(DefenseStore.TASK_TTL_MS + 1);

        assertNull(store.take("web-01"));
        assertEquals("expired", store.get("d1").state);
    }

    @Test
    void updateResultOnlyAppliesFromDeliveredOrRunning() {
        DefenseStore store = new DefenseStore(newDocs(), System::currentTimeMillis);
        store.create(command("q", "web-01", "status"), "alice", "");
        DefenseCommandResult res = new DefenseCommandResult();
        res.commandId = "q";
        res.state = "succeeded";
        store.updateResult(res);
        assertEquals("queued", store.get("q").state, "未下发的任务不能被回执推进");

        res.commandId = "missing";
        store.updateResult(res);
        assertNull(store.get("missing"));
    }

    @Test
    void listIsNewestFirstAndFiltersNodeLatest() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(newDocs(), now::get);
        store.create(command("d1", "web-01", "status"), "a", "");
        now.addAndGet(10);
        store.create(command("d2", "web-02", "status"), "a", "");
        now.addAndGet(10);
        store.create(command("d3", "web-01", "enable"), "a", "");

        List<DefenseTask> all = store.list(null);
        assertEquals(List.of("d3", "d2", "d1"), all.stream().map(t -> t.id).toList());
        assertEquals(List.of("d3", "d1"), store.list("web-01").stream().map(t -> t.id).toList());
        assertEquals("d3", store.latest("web-01").id);
        assertNull(store.latest("none"));
    }

    @Test
    void capabilitiesPersistAndAvoidNoopWrites() {
        ConfigDocumentStore docs = newDocs();
        DefenseStore store = new DefenseStore(docs, System::currentTimeMillis);
        assertFalse(store.getCap("web-01"));

        store.saveCap("web-01", false);
        assertNull(docs.load(NAMESPACE), "默认 false 再写 false 不落盘");
        store.saveCap("web-01", true);
        assertNotNull(docs.load(NAMESPACE));
        assertTrue(store.getCap("web-01"));
        assertEquals(1, store.allCaps().size());
    }

    @Test
    void survivesReloadInGoCompatibleDocumentShape() {
        ConfigDocumentStore docs = newDocs();
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(docs, now::get);
        store.saveCap("web-01", true);
        store.create(command("d1", "web-01", "enable"), "alice", "10.0.0.9");

        DefenseStore reloaded = new DefenseStore(docs, now::get);
        assertNull(reloaded.loadError());
        assertEquals("queued", reloaded.get("d1").state);
        assertEquals("enable", reloaded.get("d1").type);
        assertEquals(List.of("127.0.0.1", "::1", "10.0.0.9"), reloaded.get("d1").ignoreIPs);
        assertTrue(reloaded.getCap("web-01"));
    }

    @Test
    void expiresOverdueOnLoadAndSave() {
        ConfigDocumentStore docs = newDocs();
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, NAMESPACE, null, "json");
        String stale = """
                {"tasks":[{"id":"stale","type":"enable","node":"web-01","createdAt":1,"expiresAt":2,"state":"queued"}],
                 "caps":{"web-01":true}}
                """;
        persister.save(stale.getBytes(StandardCharsets.UTF_8), "");
        AtomicLong now = new AtomicLong(1000);
        DefenseStore store = new DefenseStore(docs, now::get);
        DefenseTask t = store.get("stale");
        assertEquals("expired", t.state, "加载时回收超时任务");
        assertEquals("任务超时未完成", t.message);

        // 运行时状态变化触发落盘前也会自愈
        DefenseTask pending = new DefenseTask();
        pending.id = "p1";
        pending.node = "web-02";
        pending.type = "status";
        pending.state = "queued";
        pending.createdAt = 1000;
        pending.expiresAt = 2000;
        pending.ignoreIPs = List.of();
        store.tasks.put("p1", pending);
        now.set(3000);
        store.save();
        assertEquals("expired", store.get("p1").state);
        assertEquals("任务超时未完成", store.get("p1").message);
    }

    @Test
    void prunesOldestFinishedBeyondCapWithoutDroppingPending() {
        ConfigDocumentStore docs = newDocs();
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(docs, now::get);
        long base = now.get();

        DefenseTask pendingOldest = new DefenseTask();
        pendingOldest.id = "pending-oldest";
        pendingOldest.node = "web-01";
        pendingOldest.state = "queued";
        pendingOldest.createdAt = base - 2000;
        pendingOldest.expiresAt = base + 3_600_000;
        pendingOldest.ignoreIPs = List.of();
        store.tasks.put(pendingOldest.id, pendingOldest);

        DefenseTask pendingDelivered = new DefenseTask();
        pendingDelivered.id = "pending-2";
        pendingDelivered.node = "web-01";
        pendingDelivered.state = "delivered";
        pendingDelivered.createdAt = base - 1000;
        pendingDelivered.expiresAt = base + 3_600_000;
        pendingDelivered.ignoreIPs = List.of();
        store.tasks.put(pendingDelivered.id, pendingDelivered);

        for (int i = 0; i < DefenseStore.MAX_TASKS + 5; i++) {
            DefenseTask done = new DefenseTask();
            done.id = String.format("done-%03d", i);
            done.node = "web-01";
            done.state = "succeeded";
            done.createdAt = base + i;
            done.ignoreIPs = List.of();
            store.tasks.put(done.id, done);
        }

        store.save();

        assertEquals(DefenseStore.MAX_TASKS, store.tasks.size());
        assertEquals("queued", store.get("pending-oldest").state, "未结束任务永不丢弃");
        assertEquals("delivered", store.get("pending-2").state);
        assertNull(store.get("done-000"), "丢弃最老的已结束任务");
        assertNotNull(store.get("done-" + (DefenseStore.MAX_TASKS + 4)));

        DefenseStore reloaded = new DefenseStore(docs, now::get);
        assertEquals(DefenseStore.MAX_TASKS, reloaded.tasks.size(), "加载时再次自愈并重写文档");
    }

    @Test
    void doesNotDropPendingToSatisfyCap() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(newDocs(), now::get);
        long base = now.get();
        for (int i = 0; i < DefenseStore.MAX_TASKS + 10; i++) {
            DefenseTask q = new DefenseTask();
            q.id = "q-" + i;
            q.node = "web-01";
            q.state = "queued";
            q.createdAt = base + i;
            q.expiresAt = base + 3_600_000 + i;
            q.ignoreIPs = List.of();
            store.tasks.put(q.id, q);
        }
        store.save();
        assertEquals(DefenseStore.MAX_TASKS + 10, store.tasks.size());
    }

    @Test
    void parseFailureDisablesWrites() {
        ConfigDocumentStore docs = newDocs();
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, NAMESPACE, null, "json");
        persister.save("broken".getBytes(StandardCharsets.UTF_8), "");
        String original = docs.load(NAMESPACE).payload();

        DefenseStore store = new DefenseStore(docs, System::currentTimeMillis);
        assertNotNull(store.loadError());
        store.create(command("d1", "web-01", "status"), "a", "");
        assertEquals(original, docs.load(NAMESPACE).payload(), "读取失败后不允许覆盖文档");
    }

    @Test
    void expireOverduePublicSavesOnlyWhenChanged() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        ConfigDocumentStore docs = newDocs();
        DefenseStore store = new DefenseStore(docs, now::get);
        store.create(command("d1", "web-01", "enable"), "a", "");
        long version = docs.load(NAMESPACE).version();

        store.expireOverdue();
        assertEquals(version, docs.load(NAMESPACE).version(), "无过期任务不写库");

        now.addAndGet(DefenseStore.TASK_TTL_MS + 1);
        store.expireOverdue();
        assertEquals("expired", store.get("d1").state);
        assertTrue(docs.load(NAMESPACE).version() > version);
    }

    @Test
    void takeExpiresOnlyChosenQueuedTask() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        DefenseStore store = new DefenseStore(newDocs(), now::get);
        store.create(command("d1", "web-01", "enable"), "a", "");
        store.create(command("d2", "web-01", "disable"), "a", "");
        DefenseCommand first = store.take("web-01");
        assertNotNull(first);
        assertEquals("d1", first.id, "按创建顺序下发");
        assertEquals("queued", store.get("d2").state, "第二条保持排队");
    }
}
