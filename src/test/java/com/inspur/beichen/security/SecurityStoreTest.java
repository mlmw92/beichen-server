package com.inspur.beichen.security;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 安全存储：事件去重/裁剪、基线、护栏风险、防护状态与配置文档持久化。 */
class SecurityStoreTest {

    private static final String NAMESPACE = "security";

    private static ConfigDocumentStore newDocs() {
        return new ConfigDocumentStore(TestDb.newJdbc());
    }

    private static SecurityEvent event(String id, String node, String category, String severity) {
        SecurityEvent e = new SecurityEvent();
        e.id = id;
        e.node = node;
        e.category = category;
        e.severity = severity;
        e.message = "msg-" + id;
        e.timestamp = 1000;
        return e;
    }

    private static SecurityBaseline baseline(String node, double score, long checkedAt) {
        SecurityBaseline b = new SecurityBaseline();
        b.node = node;
        b.score = score;
        b.checkedAt = checkedAt;
        List<SecurityBaselineItem> items = new ArrayList<>();
        SecurityBaselineItem it = new SecurityBaselineItem();
        it.key = "ssh_root_login";
        it.name = "禁止 root 登录";
        it.pass = true;
        it.severity = "high";
        it.weight = 10;
        it.score = 10;
        items.add(it);
        b.items = items;
        return b;
    }

    private static String storedPayload(ConfigDocumentStore docs) {
        ConfigDocumentStore.Document doc = docs.load(NAMESPACE);
        return doc == null ? null : doc.payload();
    }

    @Test
    void coalescesWritesUntilFlush() {
        ConfigDocumentStore docs = newDocs();
        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);

        store.ingest("web-01", List.of(event("e1", "web-01", "ssh_audit", "info")), null);
        assertNull(docs.load(NAMESPACE), "Ingest 只标脏，不立即写库");
        assertEquals(1, store.count());

        store.flush();
        assertNotNull(docs.load(NAMESPACE), "Flush 后写入配置文档");
    }

    @Test
    void ingestDeduplicatesEventsAndReturnsNewestFirst() {
        ConfigDocumentStore docs = newDocs();
        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);
        SecurityEvent e1 = event("e1", "", "fim", "warning");
        SecurityEvent e2 = event("e2", "web-01", "ssh_bruteforce", "critical");

        store.ingest("web-01", List.of(e1, e2), null);
        store.ingest("web-01", List.of(event("e1", "web-01", "fim", "warning")), null);

        assertEquals(2, store.count(), "重复 ID 跳过");
        List<SecurityEvent> events = store.events(0, null, null);
        assertEquals("e2", events.get(0).id, "倒序返回");
        assertEquals("e1", events.get(1).id);
        assertEquals("web-01", events.get(1).node, "空节点用入参补齐");

        assertEquals(1, store.events(0, "fim", null).size());
        assertEquals(2, store.events(0, null, "web-01").size());
        assertEquals(1, store.events(1, null, null).size(), "limit 截断");
        assertEquals(0, store.events(0, "nope", null).size());
    }

    @Test
    void trimsEventsToMaxTwoThousandKeepingNewest() {
        SecurityStore store = new SecurityStore(newDocs(), System::currentTimeMillis);
        List<SecurityEvent> batch = new ArrayList<>(SecurityStore.MAX_EVENTS + 5);
        for (int i = 0; i < SecurityStore.MAX_EVENTS + 5; i++) {
            batch.add(event("e-" + i, "web-01", "fim", "info"));
        }
        store.ingest("web-01", batch, null);

        assertEquals(SecurityStore.MAX_EVENTS, store.count());
        List<SecurityEvent> all = store.events(0, null, null);
        assertEquals("e-" + (SecurityStore.MAX_EVENTS + 4), all.get(0).id);
        assertEquals("e-5", all.get(all.size() - 1).id, "最旧的 5 条被裁掉");
    }

    @Test
    void summaryAggregatesScoreEventsRiskNodesAndFim() {
        SecurityStore store = new SecurityStore(newDocs(), System::currentTimeMillis);
        store.ingest("web-01", List.of(
                event("e1", "web-01", "fim", "warning"),
                event("e2", "web-01", "ssh_audit", "info"),
                event("e3", "web-02", "ssh_bruteforce", "critical")), null);
        store.ingest("web-01", null, baseline("web-01", 60, 1));
        store.ingest("web-02", null, baseline("web-02", 80, 1));

        SecurityStore.SecuritySummary s = store.summary(System::currentTimeMillis);
        assertEquals(70.0, s.score, 0.0001);
        assertEquals(3, s.eventCount);
        assertEquals(2, s.riskNodes, "warning/critical 事件节点去重");
        assertEquals(1, s.fimChanges);
        assertEquals(2, s.baselineHosts);
    }

    @Test
    void baselinesSortedByScoreThenNode() {
        SecurityStore store = new SecurityStore(newDocs(), System::currentTimeMillis);
        store.ingest("b", null, baseline("b", 80, 1));
        store.ingest("a", null, baseline("a", 80, 1));
        store.ingest("c", null, baseline("c", 60, 1));

        List<SecurityBaseline> list = store.baselines();
        assertEquals(List.of("c", "a", "b"), list.stream().map(b -> b.node).toList());
    }

    @Test
    void baselineCheckedAtOnlyDoesNotRewriteDocument() {
        ConfigDocumentStore docs = newDocs();
        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);
        store.ingest("web-01", null, baseline("web-01", 80, 1));
        store.flush();
        String first = storedPayload(docs);

        store.ingest("web-01", null, baseline("web-01", 80, 2));
        assertEquals(2, store.baselines().get(0).checkedAt, "内存保留最新检查时间");
        store.flush();
        assertEquals(first, storedPayload(docs), "只改 CheckedAt 不应重写文档");

        store.ingest("web-01", null, baseline("web-01", 60, 3));
        store.flush();
        assertNotEquals(first, storedPayload(docs), "评分变化应写入");
        assertEquals(60, store.baselines().get(0).score);
    }

    @Test
    void defenseStatusIgnoresUpdatedAtOnlyForWrites() {
        ConfigDocumentStore docs = newDocs();
        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);
        DefenseStatus st = new DefenseStatus();
        st.node = "web-01";
        st.running = true;
        st.updatedAt = 1;
        store.saveDefenseStatus("web-01", st);
        store.flush();
        String first = storedPayload(docs);

        DefenseStatus same = new DefenseStatus();
        same.node = "web-01";
        same.running = true;
        same.updatedAt = 2;
        store.saveDefenseStatus("web-01", same);
        store.flush();
        assertEquals(first, storedPayload(docs), "只有 UpdatedAt 变化不应重写");
        assertEquals(2, store.getDefenseStatus("web-01").updatedAt, "内存保留最新值");

        DefenseStatus changed = new DefenseStatus();
        changed.node = "web-01";
        changed.running = false;
        changed.updatedAt = 3;
        store.saveDefenseStatus("web-01", changed);
        store.flush();
        assertNotEquals(first, storedPayload(docs));
        assertFalse(store.getDefenseStatus("web-01").running);
        assertEquals(1, store.listDefenseStatus().size());
    }

    @Test
    void guardRiskFirstSightingDerivesEventAndRepeatedReportDoesNotDuplicate() {
        ConfigDocumentStore docs = newDocs();
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        SecurityStore store = new SecurityStore(docs, now::get);
        GuardRisk exec = new GuardRisk("exec", "/opt/app/bin", "/opt/app/bin/app", "app.service");
        GuardRisk persistence = new GuardRisk("persistence", "/etc/cron.d", "/etc/cron.d", "");

        store.saveGuardRisks("web-01", List.of(exec), true);
        List<SecurityEvent> derived = store.events(0, "guard_risk", null);
        assertEquals(1, derived.size());
        SecurityEvent ev = derived.get(0);
        assertEquals("critical", ev.severity);
        assertEquals("web-01", ev.node);
        assertEquals(exec.describe(), ev.message);
        assertEquals("/opt/app/bin", ev.detail.get("allowedDir"));
        assertEquals("app.service", ev.detail.get("unit"));

        for (int i = 0; i < 4; i++) {
            store.saveGuardRisks("web-01", List.of(exec), true);
        }
        assertEquals(1, store.events(0, "guard_risk", null).size(), "重复上报不新增事件");

        store.saveGuardRisks("web-01", List.of(persistence, exec), true);
        store.saveGuardRisks("web-01", List.of(exec, persistence), true);
        assertEquals(2, store.events(0, "guard_risk", null).size(), "顺序变化不算新事件");
    }

    @Test
    void guardRiskClearingStateKeepsEventAndDistinguishesNotReported() {
        SecurityStore store = new SecurityStore(newDocs(), System::currentTimeMillis);
        GuardRisk exec = new GuardRisk("exec", "/opt/app/bin", "/opt/app/bin/app", "app.service");
        store.saveGuardRisks("web-01", List.of(exec), true);
        store.saveGuardRisks("web-01", List.of(), true);

        GuardRiskState fixed = store.getGuardRisks("web-01");
        assertTrue(fixed.reported);
        assertTrue(fixed.risks.isEmpty(), "收掉配置后状态清空");
        assertEquals(1, store.events(0, "guard_risk", null).size(), "历史事件保留");

        store.saveGuardRisks("old-01", null, false);
        GuardRiskState old = store.getGuardRisks("old-01");
        assertFalse(old.reported, "未上报与已检查无风险必须区分");
        assertTrue(old.risks.isEmpty());

        List<GuardRiskState> all = store.listGuardRisks();
        assertEquals(List.of("old-01", "web-01"), all.stream().map(s -> s.node).toList());
    }

    @Test
    void guardRisksSurviveReloadAndAreCompatibleWithGoDocumentShape() {
        ConfigDocumentStore docs = newDocs();
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, NAMESPACE, null, "json");
        String goRaw = """
                {"events":[{"id":"e1","node":"web-01","category":"ssh_audit","severity":"info","message":"m","timestamp":5}],
                 "baseline":{"web-01":{"node":"web-01","score":88.5,"items":[{"key":"k","name":"n","pass":true,"severity":"low","weight":1,"score":1}],"checkedAt":9}},
                 "defenseStatus":{"web-01":{"node":"web-01","supported":true,"installed":true,"running":true,"managedJail":false,"firewallVerified":false,"updatedAt":7}},
                 "guardRisks":{"web-01":{"node":"web-01","risks":[{"kind":"persistence","allowedDir":"/etc/cron.d","exposed":"/etc/cron.d"}],"reported":true,"reportedAt":8}}}
                """;
        persister.save(goRaw.getBytes(StandardCharsets.UTF_8), "");

        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);
        assertNull(store.loadError());
        assertEquals(1, store.count());
        assertEquals(88.5, store.baselines().get(0).score);
        assertTrue(store.getDefenseStatus("web-01").running);
        GuardRiskState state = store.getGuardRisks("web-01");
        assertTrue(state.reported);
        assertEquals("/etc/cron.d", state.risks.get(0).allowedDir);
    }

    @Test
    void parseFailureSetsLoadErrorAndRefusesWrites() {
        ConfigDocumentStore docs = newDocs();
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, NAMESPACE, null, "json");
        persister.save("not-json".getBytes(StandardCharsets.UTF_8), "");
        String original = storedPayload(docs);

        SecurityStore store = new SecurityStore(docs, System::currentTimeMillis);
        assertNotNull(store.loadError());
        store.ingest("web-01", List.of(event("e1", "web-01", "fim", "info")), null);
        store.flush();
        assertEquals(original, storedPayload(docs), "读取失败后禁止写入以免覆盖原数据");
    }

    @Test
    void eventsAndBaselinesReturnCopiesNotSharedState() {
        SecurityStore store = new SecurityStore(newDocs(), System::currentTimeMillis);
        store.ingest("web-01", List.of(event("e1", "web-01", "fim", "info")), baseline("web-01", 70, 1));
        SecurityEvent first = store.events(0, null, null).get(0);
        first.nodeIp = "9.9.9.9";
        SecurityBaseline b = store.baselines().get(0);
        b.displayName = "changed";
        assertEquals(null, store.events(0, null, null).get(0).nodeIp);
        assertNull(store.baselines().get(0).displayName);
    }
}
