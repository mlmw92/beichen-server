package com.inspur.beichen.approval;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 审批单状态机：创建、列表呈现、审批、执行、撤回、过期与持久化。 */
class ApprovalStoreTest {

    private ConfigDocumentStore docs;
    private ApprovalStore store;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        docs = new ConfigDocumentStore(TestDb.newJdbc());
        store = new ApprovalStore(persister(docs), now::get);
    }

    private static ConfigDocumentPersister persister(ConfigDocumentStore docs) {
        return new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json");
    }

    private static ApprovalRequest request(String title, String node) {
        ApprovalRequest r = new ApprovalRequest();
        r.kind = ApprovalConfig.ENTRY_DEFENSE;
        r.node = node;
        r.title = title;
        r.requester = "ops1";
        r.requesterIP = "10.0.0.9";
        r.reason = "排查";
        return r;
    }

    @Test
    void createAssignsIdStateAndExpiryAndPersists() {
        ApprovalRequest saved = store.create(request("封禁 1.2.3.4", "web-01"), 30 * 60_000L);

        assertEquals("ap-1", saved.id);
        assertEquals(ApprovalStore.STATE_PENDING, saved.state);
        assertEquals(now.get(), saved.createdAt);
        assertEquals(now.get() + 30 * 60_000L, saved.expireAt);
        assertNotNull(docs.load(ApprovalStore.NAMESPACE), "创建即落盘");

        ApprovalRequest second = store.create(request("解封 1.2.3.4", "web-01"), 0);
        assertEquals("ap-2", second.id, "序号递增");
        assertEquals(30 * 60_000L, second.expireAt - second.createdAt, "非法 TTL 回退默认 30 分钟");
    }

    @Test
    void listReturnsNewestFirstAndPresentsExpiredBeforeStateFilter() {
        ApprovalRequest old = store.create(request("旧单", "web-01"), 1);
        now.addAndGet(10);
        ApprovalRequest fresh = store.create(request("新单", "web-02"), 30 * 60_000L);
        now.addAndGet(2);
        old.expireAt = now.get() - 1;

        List<ApprovalRequest> all = store.list(new ApprovalStore.Filter());
        assertEquals(List.of(fresh.id, old.id), all.stream().map(r -> r.id).toList());
        assertEquals(ApprovalStore.STATE_EXPIRED, all.get(1).state, "读取时把超时 pending 呈现为 expired");

        List<ApprovalRequest> expired = store.list(new ApprovalStore.Filter().state(ApprovalStore.STATE_EXPIRED));
        assertEquals(List.of(old.id), expired.stream().map(r -> r.id).toList(),
                "状态过滤必须在超时呈现之后");

        List<ApprovalRequest> mine = store.list(new ApprovalStore.Filter().excludeRequester("ops1"));
        assertTrue(mine.isEmpty());
    }

    @Test
    void decideEnforcesPendingExpiryAndNoSelfApproval() {
        ApprovalRequest self = store.create(request("自己批自己", "web-01"), 30 * 60_000L);
        ApprovalStore.ApprovalException selfErr = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.decide(self.id, "ops1", true, ""));
        assertEquals(ApprovalStore.Error.SELF_APPROVAL, selfErr.kind());

        ApprovalRequest ok = store.create(request("别人批", "web-01"), 30 * 60_000L);
        ApprovalRequest approved = store.decide(ok.id, "ops2", true, "核对通过");
        assertEquals(ApprovalStore.STATE_APPROVED, approved.state);
        assertEquals("ops2", approved.decidedBy);
        assertEquals("核对通过", approved.decision);

        ApprovalStore.ApprovalException again = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.decide(ok.id, "ops3", true, ""));
        assertEquals(ApprovalStore.Error.NOT_PENDING, again.kind(), "先判状态，再判自批");

        ApprovalRequest late = store.create(request("超时单", "web-01"), 1);
        now.addAndGet(10);
        ApprovalStore.ApprovalException expired = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.decide(late.id, "ops2", true, ""));
        assertEquals(ApprovalStore.Error.EXPIRED, expired.kind());
        assertEquals(ApprovalStore.STATE_EXPIRED, store.get(late.id).state);
        assertEquals("超时未审批，动作未执行", store.get(late.id).message);
    }

    @Test
    void markExecutedOnlyAcceptsApprovedAndRecordsFailure() {
        ApprovalRequest r = store.create(request("执行", "web-01"), 30 * 60_000L);
        ApprovalStore.ApprovalException notApproved = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.markExecuted(r.id, "ops-1", null));
        assertEquals(ApprovalStore.Error.NOT_PENDING, notApproved.kind());

        store.decide(r.id, "ops2", true, "");
        ApprovalRequest done = store.markExecuted(r.id, "ops-1", null);
        assertEquals(ApprovalStore.STATE_EXECUTED, done.state);
        assertEquals("ops-1", done.taskId);
        assertTrue(done.message.contains("ops-1"));

        ApprovalRequest failed = store.create(request("失败", "web-01"), 30 * 60_000L);
        store.decide(failed.id, "ops2", true, "");
        ApprovalRequest after = store.markExecuted(failed.id, "", new IllegalStateException("节点离线"));
        assertEquals(ApprovalStore.STATE_FAILED, after.state);
        assertEquals("节点离线", after.message);
    }

    @Test
    void cancelOnlyRequesterCanCancelPending() {
        ApprovalRequest r = store.create(request("撤回", "web-01"), 30 * 60_000L);
        ApprovalStore.ApprovalException other = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.cancel(r.id, "ops2"));
        assertEquals(ApprovalStore.Error.NOT_REQUESTER, other.kind());

        ApprovalRequest cancelled = store.cancel(r.id, "ops1");
        assertEquals(ApprovalStore.STATE_CANCELLED, cancelled.state);
        assertEquals("申请人撤回", cancelled.decision);

        ApprovalStore.ApprovalException again = assertThrows(ApprovalStore.ApprovalException.class,
                () -> store.cancel(r.id, "ops1"));
        assertEquals(ApprovalStore.Error.NOT_PENDING, again.kind());
    }

    @Test
    void expireOverduePersistsOnlyPending() {
        ApprovalRequest pending = store.create(request("待批", "web-01"), 1);
        ApprovalRequest approved = store.create(request("已批", "web-01"), 30 * 60_000L);
        store.decide(approved.id, "ops2", true, "");
        now.addAndGet(10);

        assertEquals(1, store.expireOverdue());
        assertEquals(ApprovalStore.STATE_EXPIRED, store.get(pending.id).state);
        assertEquals(ApprovalStore.STATE_APPROVED, store.get(approved.id).state);
        assertEquals(0, store.expireOverdue());
    }

    @Test
    void pruneOnlyEvictsOldestTerminalRequests() {
        store.setLimit(2);
        ApprovalRequest pending = store.create(request("待批", "web-01"), 30 * 60_000L);
        ApprovalRequest done1 = store.create(request("已批一", "web-01"), 30 * 60_000L);
        store.decide(done1.id, "ops2", true, "");
        store.markExecuted(done1.id, "ops-1", null);
        now.addAndGet(5);
        ApprovalRequest done2 = store.create(request("已批二", "web-01"), 30 * 60_000L);
        store.decide(done2.id, "ops2", true, "");
        store.markExecuted(done2.id, "ops-2", null);

        assertNotNull(store.get(pending.id), "待审批永不淘汰");
        assertNull(store.get(done1.id), "淘汰最老终态");
        assertNotNull(store.get(done2.id));
    }

    @Test
    void reloadRestoresRequestsAndSequence() {
        ApprovalRequest a = store.create(request("甲", "web-01"), 30 * 60_000L);
        ApprovalRequest b = store.create(request("乙", "web-02"), 30 * 60_000L);

        ApprovalStore reloaded = new ApprovalStore(persister(docs), now::get);
        assertNull(reloaded.loadError());
        assertEquals(a.id, reloaded.get(a.id).id);
        assertEquals(b.id, reloaded.get(b.id).id);
        assertEquals("ap-3", reloaded.create(request("丙", "web-03"), 30 * 60_000L).id,
                "序号从落盘值继续");
    }

    @Test
    void corruptDocumentBlocksWrites() {
        ConfigDocumentStore corrupt = new ConfigDocumentStore(TestDb.newJdbc());
        new ConfigDocumentPersister(corrupt, ApprovalStore.NAMESPACE, null, "json")
                .save("not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8), "");

        ApprovalStore broken = new ApprovalStore(persister(corrupt), now::get);
        assertNotNull(broken.loadError());
        ApprovalRequest saved = broken.create(request("不会落盘", "web-01"), 30 * 60_000L);
        assertEquals("ap-1", saved.id);
        assertEquals(1, broken.list(new ApprovalStore.Filter()).size());
        assertEquals("not-json", new String(corrupt.load(ApprovalStore.NAMESPACE) == null ? new byte[0]
                : decode(corrupt), java.nio.charset.StandardCharsets.UTF_8), "读取失败时拒绝覆盖原文档");
    }

    private static byte[] decode(ConfigDocumentStore docs) {
        try {
            return new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json").load();
        } catch (RuntimeException e) {
            return new byte[0];
        }
    }

    @Test
    void targetsUsesNodesForBatchAndNodeForSingle() {
        ApprovalRequest single = request("单节点", "web-01");
        assertEquals(List.of("web-01"), single.targets());

        ApprovalRequest batch = request("批量", "web-01");
        batch.nodes = List.of("web-01", "web-02");
        assertEquals(List.of("web-01", "web-02"), batch.targets());

        ApprovalRequest system = request("升级", null);
        assertEquals(List.of(), system.targets());
        assertEquals(Map.of(), system.params == null ? Map.of() : system.params);
    }
}
