package com.inspur.beichen.ops;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalController;
import com.inspur.beichen.approval.ApprovalExecutor;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.audit.AuditEvent;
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

/** 写类 Ops 动作接入审批门禁、危险参数强制审批与审计。 */
class OpsWriteApprovalTest {

    private ApprovalStore approvals;
    private ApprovalConfigStore config;
    private OpsService ops;
    private NodeRegistry nodes;
    private AuditStore audit;
    private OpsController controller;
    private ApprovalController approvalController;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        ops = new OpsService(new OpsStore(TestDb.newJdbc()));
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        register("h1");
        register("h2");
        ops.saveCaps("h1", List.of("svc.status", "node.diagnostics", "svc.restart"));
        ops.saveCaps("h2", List.of("svc.status", "node.diagnostics", "svc.restart"));
        ApprovalGate gate = new ApprovalGate(approvals, config, audit);
        controller = new OpsController(ops, nodes, gate, audit);
        approvalController = new ApprovalController(approvals, config,
                new ApprovalExecutor(null, nodes, ops), nodes, audit);
    }

    private void register(String name) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = "default";
        p.ip = "10.0.0.1";
        nodes.register(p);
    }

    private static AuthPrincipal principal(String user, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms), Scope.global(), 0);
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/ops/tasks");
        r.setRemoteAddr("10.9.8.7:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    private void enableOpsWriteApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_OPS_WRITE);
        config.set(cfg);
    }

    @Test
    void catalogExposesWriteActionAndDangerRules() {
        ResponseEntity<?> res = controller.actions(null, null, principal("u1", "ops:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<OpsAction> actions = (List<OpsAction>) body(res).get("actions");
        assertEquals(List.of("node.diagnostics", "svc.status", "svc.restart", "file.push"),
                actions.stream().map(OpsAction::kind).toList());
        OpsAction restart = actions.get(2);
        assertEquals("重启服务", restart.title());
        assertFalse(restart.readOnly());
        @SuppressWarnings("unchecked")
        List<DangerRules.Rule> rules = (List<DangerRules.Rule>) body(res).get("dangerRules");
        assertEquals(3, rules.size());
    }

    @Test
    void writeActionEntersApprovalWithoutCreatingTask() {
        enableOpsWriteApproval();

        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.restart", Map.of("unit", "nginx.service"), "滚动重启"),
                principal("ops1", "ops:exec"), request());

        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(String.valueOf(body(res).get("message")).contains("尚未下发"));
        assertTrue(ops.store().list(10, null, null, null, null).isEmpty(), "待审批时不得创建任务");

        List<ApprovalRequest> list = approvals.list(new ApprovalStore.Filter());
        assertEquals(1, list.size());
        ApprovalRequest req = list.get(0);
        assertEquals(ApprovalConfig.ENTRY_OPS_WRITE, req.kind);
        assertEquals("svc.restart", req.opsKind);
        assertEquals("h1", req.node);
        assertEquals(Map.of("unit", "nginx.service"), req.params);
        assertEquals("ops1", req.requester);
        assertEquals("10.9.8.7", req.requesterIP);
        assertEquals("重启服务（写操作） @ h1", req.title);
        assertTrue(audit.list(20, null, "approval").stream()
                .anyMatch(e -> "create:ops:write".equals(e.action)));
    }

    @Test
    void approvingExecutesWriteActionAsRequester() {
        enableOpsWriteApproval();
        ResponseEntity<?> pending = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.restart", Map.of("unit", "nginx.service"), "滚动重启"),
                principal("ops1", "ops:exec"), request());
        String id = String.valueOf(((Map<?, ?>) body(pending).get("approval")).get("id"));

        ResponseEntity<?> res = approvalController.approve(id,
                new ApprovalController.Decision("已核对维护窗口"),
                principal("ops2", "approval:approve", "ops:exec"),
                request());

        assertEquals(200, res.getStatusCode().value());
        ApprovalRequest decided = approvals.get(id);
        assertEquals(ApprovalStore.STATE_EXECUTED, decided.state);
        assertNotNull(decided.taskId);
        OpsTask task = ops.store().get(decided.taskId);
        assertNotNull(task);
        assertEquals("svc.restart", task.kind);
        assertEquals("h1", task.node);
        assertEquals("nginx.service", task.params.get("unit"));
        assertEquals("ops1", task.operator);
        assertEquals("10.9.8.7", task.operatorIP);
        assertEquals("滚动重启", task.reason);
    }

    @Test
    void readOnlyActionBypassesApprovalEvenWhenEnabled() {
        enableOpsWriteApproval();

        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.status", Map.of("unit", "nginx.service"), ""),
                principal("ops1", "ops:exec"), request());

        assertEquals(201, res.getStatusCode().value());
        assertNull(body(res).get("pending"));
        assertNotNull(body(res).get("task"));
        assertTrue(approvals.list(new ApprovalStore.Filter()).isEmpty());
    }

    @Test
    void batchWriteActionApprovalCoversOnlyEligibleNodes() {
        register("h3");
        nodes.get("h3").orElseThrow().status = "offline";
        enableOpsWriteApproval();

        ResponseEntity<?> res = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h1", "h2", "h3"), "svc.restart", Map.of("unit", "nginx.service"), "批量重启"),
                principal("ops1", "ops:exec"), request());

        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(ops.store().list(10, null, null, null, null).isEmpty(), "待审批时不得创建任务");

        ApprovalRequest req = approvals.list(new ApprovalStore.Filter()).get(0);
        assertEquals(ApprovalConfig.ENTRY_OPS_WRITE, req.kind);
        assertEquals("svc.restart", req.opsKind);
        assertEquals("h1", req.node);
        assertEquals(List.of("h1", "h2"), req.nodes);
        assertEquals("2", req.extra.get("nodes"));
        assertEquals("1", req.extra.get("skipped"));
        assertEquals("重启服务（写操作） @ 2 个节点", req.title);

        ResponseEntity<?> approved = approvalController.approve(req.id,
                new ApprovalController.Decision(""), principal("ops2", "approval:approve", "ops:exec"),
                request());
        assertEquals(200, approved.getStatusCode().value());
        ApprovalRequest decided = approvals.get(req.id);
        assertEquals(ApprovalStore.STATE_EXECUTED, decided.state);
        List<OpsTask> tasks = ops.store().list(10, null, null, null, decided.taskId);
        assertEquals(2, tasks.size());
        for (OpsTask t : tasks) {
            assertEquals("svc.restart", t.kind);
            assertEquals("ops1", t.operator);
            assertEquals("10.9.8.7", t.operatorIP);
        }
    }

    @Test
    void dangerousParamForcesApprovalEvenWhenEntryNotRequired() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_DEFENSE);
        config.set(cfg);

        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.restart", Map.of("unit", "sshd.service"), "网络调整"),
                principal("ops1", "ops:exec"), request());

        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(String.valueOf(body(res).get("message")).contains("危险参数"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> danger = (List<Map<String, Object>>) body(res).get("danger");
        assertEquals(1, danger.size());
        assertEquals("restart-critical-unit", danger.get(0).get("rule"));
        assertEquals("sshd.service", danger.get(0).get("value"));
        assertTrue(ops.store().list(10, null, null, null, null).isEmpty());
        assertEquals(1, approvals.list(new ApprovalStore.Filter()).size());
        assertTrue(audit.list(20, null, "ops").stream()
                .anyMatch(e -> "danger-param".equals(e.action)));
    }

    @Test
    void dangerousParamIsAuditedWhenApprovalDisabled() {
        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.restart", Map.of("unit", "sshd.service"), ""),
                principal("ops1", "ops:exec"), request());

        assertEquals(201, res.getStatusCode().value());
        assertTrue(approvals.list(new ApprovalStore.Filter()).isEmpty());
        List<AuditEvent> events = audit.list(20, null, "ops");
        AuditEvent danger = events.stream().filter(e -> "danger-param".equals(e.action)).findFirst().orElse(null);
        assertNotNull(danger, "审批关闭时危险参数也必须留痕");
        assertTrue(danger.detail.contains("unit=sshd.service"));
        assertTrue(danger.detail.contains("restart-critical-unit"));
    }

    @Test
    void offlineNodeIsRejectedForCreateAndBatch() {
        register("h3");
        nodes.get("h3").orElseThrow().status = "offline";

        ResponseEntity<?> single = controller.create(new OpsController.CreateTaskRequest(
                "h3", "svc.status", Map.of("unit", "nginx.service"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(409, single.getStatusCode().value());
        assertTrue(String.valueOf(body(single).get("error")).contains("不在线"));

        ResponseEntity<?> batch = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h3"), "svc.status", Map.of("unit", "nginx.service"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(409, batch.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> b = (Map<String, Object>) body(batch).get("batch");
        @SuppressWarnings("unchecked")
        List<OpsService.BatchItem> items = (List<OpsService.BatchItem>) b.get("items");
        assertEquals(1, items.size());
        assertFalse(items.get(0).ok());
        assertTrue(items.get(0).error().contains("不在线"));
    }

    @Test
    void createAndBatchRecordOpsAudit() {
        ResponseEntity<?> single = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.status", Map.of("unit", "nginx.service"), "排查"),
                principal("ops1", "ops:exec"), request());
        assertEquals(201, single.getStatusCode().value());
        assertTrue(audit.list(20, null, "ops").stream()
                .anyMatch(e -> "create:svc.status".equals(e.action)));

        ResponseEntity<?> batch = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h1", "h2"), "svc.status", Map.of("unit", "nginx.service"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(201, batch.getStatusCode().value());
        assertTrue(audit.list(20, null, "ops").stream()
                .anyMatch(e -> "create-batch:svc.status".equals(e.action)));
    }
}
