package com.inspur.beichen.security;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalController;
import com.inspur.beichen.approval.ApprovalExecutor;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 入侵防御处置接入双人复核：开启后 202 待审批，批准后以申请人身份执行。 */
class DefenseApprovalTest {

    private ApprovalStore approvals;
    private ApprovalConfigStore config;
    private SecurityStore security;
    private DefenseStore defense;
    private NodeRegistry nodes;
    private AuditStore audit;
    private DefenseController defenseController;
    private ApprovalController approvalController;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        security = new SecurityStore(docs, now::get);
        defense = new DefenseStore(docs, now::get);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        registerNode("web-01", "g1", "10.0.0.1");
        defense.saveCap("web-01", true);
        ApprovalGate gate = new ApprovalGate(approvals, config, audit);
        defenseController = new DefenseController(security, defense, nodes, audit,
                now::get, gate);
        approvalController = new ApprovalController(approvals, config,
                new ApprovalExecutor(defense, nodes, null), nodes, audit);
    }

    private void registerNode(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private static AuthPrincipal principal(String user, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms), Scope.global(), 0);
    }

    private static MockHttpServletRequest request(String path) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
        r.setRemoteAddr("10.9.8.7:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    private void enableDefenseApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_DEFENSE);
        config.set(cfg);
    }

    @Test
    void enabledGateReturnsPendingWithoutCreatingTask() {
        enableDefenseApproval();

        ResponseEntity<?> res = defenseController.action("web-01", "enable",
                principal("ops1", "security:write"), request("/api/v1/security/defense/web-01/enable"));

        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(String.valueOf(body(res).get("message")).contains("尚未下发"));
        assertTrue(defense.list("web-01").isEmpty(), "待审批时不得创建防护任务");

        List<ApprovalRequest> list = approvals.list(new ApprovalStore.Filter());
        assertEquals(1, list.size());
        ApprovalRequest req = list.get(0);
        assertEquals(ApprovalConfig.ENTRY_DEFENSE, req.kind);
        assertEquals("web-01", req.node);
        assertEquals("ops1", req.requester);
        assertEquals("10.9.8.7", req.requesterIP);
        assertEquals("enable", req.extra.get("action"));
    }

    @Test
    void approvingExecutesAsRequesterAndUsesRequesterIp() {
        enableDefenseApproval();
        ResponseEntity<?> pending = defenseController.action("web-01", "enable",
                principal("ops1", "security:write"), request("/api/v1/security/defense/web-01/enable"));
        String id = String.valueOf(((Map<?, ?>) body(pending).get("approval")).get("id"));

        ResponseEntity<?> res = approvalController.approve(id,
                new ApprovalController.Decision("已核对来源"),
                principal("ops2", "approval:approve", "security:write"),
                request("/api/v1/approvals/" + id + "/approve"));

        assertEquals(200, res.getStatusCode().value());
        assertEquals(ApprovalStore.STATE_EXECUTED, approvals.get(id).state);
        List<DefenseTask> tasks = defense.list("web-01");
        assertEquals(1, tasks.size());
        assertEquals("enable", tasks.get(0).type);
        assertEquals("ops1", tasks.get(0).operator);
        assertEquals("10.9.8.7", tasks.get(0).operatorIP);
        assertTrue(tasks.get(0).ignoreIPs.contains("10.9.8.7"));
    }

    @Test
    void statusActionBypassesApprovalEvenWhenEnabled() {
        enableDefenseApproval();

        ResponseEntity<?> res = defenseController.action("web-01", "status",
                principal("ops1", "security:write"), request("/api/v1/security/defense/web-01/status"));

        assertEquals(202, res.getStatusCode().value());
        assertNull(body(res).get("pending"));
        assertEquals(1, defense.list("web-01").size());
        assertTrue(approvals.list(new ApprovalStore.Filter()).isEmpty());
    }

    @Test
    void disabledApprovalKeepsDirectTaskCreation() {
        ResponseEntity<?> res = defenseController.action("web-01", "disable",
                principal("ops1", "security:write"), request("/api/v1/security/defense/web-01/disable"));

        assertEquals(202, res.getStatusCode().value());
        assertNull(body(res).get("pending"));
        assertEquals(1, defense.list("web-01").size());
    }
}
