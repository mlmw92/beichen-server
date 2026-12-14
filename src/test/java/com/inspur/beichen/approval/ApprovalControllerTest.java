package com.inspur.beichen.approval;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.security.DefenseStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 审批接口：列表范围、批准执行、驳回、撤回、配置与审计。 */
class ApprovalControllerTest {

    private ApprovalStore store;
    private ApprovalConfigStore config;
    private DefenseStore defense;
    private NodeRegistry nodes;
    private AuditStore audit;
    private ApprovalController controller;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        store = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        defense = new DefenseStore(docs, now::get);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        registerNode("web-01", "g1", "10.0.0.1");
        registerNode("db-01", "g2", "10.0.0.3");
        defense.saveCap("web-01", true);
        defense.saveCap("db-01", true);
        controller = new ApprovalController(store, config,
                new ApprovalExecutor(defense, nodes, null), nodes, audit);
    }

    private void registerNode(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private ApprovalRequest submit(String node, String requester) {
        ApprovalRequest r = new ApprovalRequest();
        r.kind = ApprovalConfig.ENTRY_DEFENSE;
        r.node = node;
        r.title = "入侵防御处置 enable @ " + node;
        r.requester = requester;
        r.requesterIP = "10.9.8.7";
        r.reason = "封禁扫描源";
        r.extra = Map.of("action", "enable");
        return store.create(r, 30 * 60_000L);
    }

    private static AuthPrincipal principal(String user, boolean global, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms),
                global ? Scope.global() : Scope.restricted(List.of("g1")), 0);
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/approvals/ap-1/approve");
        r.setRemoteAddr("10.1.2.3:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> approvals(ResponseEntity<?> r) {
        return (List<Map<String, Object>>) body(r).get("approvals");
    }

    @Test
    void listFiltersScopeAndSupportsMineBox() {
        ApprovalRequest g1 = submit("web-01", "ops1");
        ApprovalRequest g2 = submit("db-01", "ops1");

        ResponseEntity<?> restricted = controller.list("pending", null,
                principal("approver", false, "approval:read", "approval:approve", "security:write"));
        assertEquals(200, restricted.getStatusCode().value());
        assertEquals(List.of(g1.id), approvals(restricted).stream().map(a -> a.get("id")).toList(),
                "范围外审批单不可见");

        ResponseEntity<?> global = controller.list("pending", null,
                principal("root", true, "approval:read"));
        assertEquals(2, approvals(global).size());
        assertEquals(false, body(global).get("enabled"));

        ResponseEntity<?> mine = controller.list("mine", null, principal("ops1", true, "approval:read"));
        assertEquals(2, approvals(mine).size(), "我的申请包含自己提交的全部");
    }

    @Test
    void getHidesOutOfScopeAsNotFound() {
        ApprovalRequest g2 = submit("db-01", "ops1");
        ResponseEntity<?> denied = controller.get(g2.id,
                principal("u1", false, "approval:read"));
        assertEquals(404, denied.getStatusCode().value());
        assertEquals("审批单不存在", body(denied).get("error"));

        ApprovalRequest g1 = submit("web-01", "ops1");
        ResponseEntity<?> ok = controller.get(g1.id, principal("u1", false, "approval:read"));
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(g1.id, ((Map<?, ?>) body(ok).get("approval")).get("id"));
    }

    @Test
    void approveRejectsSelfApprovalAndMissingUnderlyingPermission() {
        ApprovalRequest r = submit("web-01", "ops1");

        ResponseEntity<?> self = controller.approve(r.id, new ApprovalController.Decision(""),
                principal("ops1", true, "approval:approve", "security:write"), request());
        assertEquals(403, self.getStatusCode().value());
        assertTrue(String.valueOf(body(self).get("error")).contains("不能批准自己"));
        assertTrue(audit.list(10, null, "approval").stream()
                .anyMatch(e -> "deny-self-approval".equals(e.action)));

        ResponseEntity<?> noUnderlying = controller.approve(r.id, new ApprovalController.Decision(""),
                principal("ops2", true, "approval:approve"), request());
        assertEquals(403, noUnderlying.getStatusCode().value());
        assertEquals("security:write", body(noUnderlying).get("permission"));
        assertEquals(ApprovalStore.STATE_PENDING, store.get(r.id).state, "拒绝不改变状态");
    }

    @Test
    void approveExecutesWithRequesterIdentityAndAudits() {
        ApprovalRequest r = submit("web-01", "ops1");

        ResponseEntity<?> res = controller.approve(r.id, new ApprovalController.Decision("核对通过"),
                principal("ops2", true, "approval:approve", "security:write"), request());
        assertEquals(200, res.getStatusCode().value());
        Map<?, ?> view = (Map<?, ?>) body(res).get("approval");
        assertEquals(ApprovalStore.STATE_EXECUTED, view.get("state"));
        assertNotNull(view.get("taskId"));

        List<com.inspur.beichen.security.DefenseTask> tasks = defense.list("web-01");
        assertEquals(1, tasks.size());
        assertEquals("enable", tasks.get(0).type);
        assertEquals("ops1", tasks.get(0).operator, "执行身份是申请人，不是审批人");
        assertEquals("10.9.8.7", tasks.get(0).operatorIP);
        assertTrue(tasks.get(0).ignoreIPs.contains("10.9.8.7"));
        assertTrue(audit.list(10, null, "approval").stream()
                .anyMatch(e -> "approve".equals(e.action)));
    }

    @Test
    void rejectRequiresReasonAndCancelOnlyOwnRequest() {
        ApprovalRequest r = submit("web-01", "ops1");

        ResponseEntity<?> empty = controller.reject(r.id, new ApprovalController.Decision(""),
                principal("ops2", true, "approval:approve", "security:write"), request());
        assertEquals(400, empty.getStatusCode().value());

        ResponseEntity<?> rejected = controller.reject(r.id, new ApprovalController.Decision("窗口外"),
                principal("ops2", true, "approval:approve", "security:write"), request());
        assertEquals(200, rejected.getStatusCode().value());
        assertEquals(ApprovalStore.STATE_REJECTED, store.get(r.id).state);
        assertEquals("窗口外", store.get(r.id).decision);

        ApprovalRequest other = submit("web-01", "ops1");
        ResponseEntity<?> denied = controller.cancel(other.id,
                principal("ops2", true, "approval:read"), request());
        assertEquals(404, denied.getStatusCode().value());

        ResponseEntity<?> cancelled = controller.cancel(other.id,
                principal("ops1", true, "approval:read"), request());
        assertEquals(200, cancelled.getStatusCode().value());
        assertEquals(ApprovalStore.STATE_CANCELLED, store.get(other.id).state);
    }

    @Test
    void configReadsEntriesAndSavesValidatedConfig() {
        ResponseEntity<?> got = controller.config();
        assertEquals(200, got.getStatusCode().value());
        assertEquals(5, ((List<?>) body(got).get("entries")).size());

        ApprovalConfig bad = new ApprovalConfig();
        bad.requireFor = List.of("nope");
        ResponseEntity<?> rejected = controller.saveConfig(bad,
                principal("admin", true, "approval:manage"), request());
        assertEquals(400, rejected.getStatusCode().value());
        assertTrue(String.valueOf(body(rejected).get("error")).contains("nope"));

        ApprovalConfig good = new ApprovalConfig();
        good.enabled = true;
        good.requireFor = List.of(ApprovalConfig.ENTRY_DEFENSE);
        good.ttlMinutes = 5;
        ResponseEntity<?> saved = controller.saveConfig(good,
                principal("admin", true, "approval:manage"), request());
        assertEquals(200, saved.getStatusCode().value());
        assertTrue(config.get().enabled);
        assertEquals(List.of(ApprovalConfig.ENTRY_DEFENSE), config.get().requireFor);
        assertTrue(audit.list(10, null, "approval").stream()
                .anyMatch(e -> "config".equals(e.action)));
    }

    @Test
    void approvalFailureIsReportedButDecisionIsRecorded() {
        ApprovalRequest r = submit("web-01", "ops1");
        nodes.remove("web-01");

        ResponseEntity<?> res = controller.approve(r.id, new ApprovalController.Decision(""),
                principal("ops2", true, "approval:approve", "security:write"), request());
        assertEquals(200, res.getStatusCode().value());
        assertNotNull(body(res).get("error"));
        assertEquals(ApprovalStore.STATE_FAILED, store.get(r.id).state);
        assertTrue(store.get(r.id).message.contains("不存在"));
    }
}
