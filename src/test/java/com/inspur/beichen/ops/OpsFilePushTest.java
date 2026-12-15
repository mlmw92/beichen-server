package com.inspur.beichen.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.AgentAuth;
import com.inspur.beichen.ingest.IngestController;
import com.inspur.beichen.ingest.Metric;
import com.inspur.beichen.ingest.MetricEnricher;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 文件分发（file.push）：目录校验、引用快照、领取注入、审批门禁与能力协商提示。 */
class OpsFilePushTest {

    private ConfigDocumentStore docs;
    private OpsStore store;
    private OpsService ops;
    private OpsFileStore files;
    private NodeRegistry nodes;
    private AuditStore audit;
    private ApprovalStore approvals;
    private ApprovalConfigStore config;
    private OpsController controller;
    private ApprovalController approvalController;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        docs = new ConfigDocumentStore(jdbc);
        store = new OpsStore(jdbc);
        ops = new OpsService(store);
        files = new OpsFileStore(docs, null, now::get);
        ops.setFileStore(files);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        register("h1");
        register("h2");
        ops.saveCaps("h1", List.of("svc.status", "file.push"));
        ops.saveCaps("h2", List.of("svc.status", "file.push"));
        audit = new AuditStore(jdbc, null, "");
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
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

    @Test
    void catalogAndValidationForFilePush() {
        OpsAction action = OpsCatalog.find("file.push");
        assertNotNull(action);
        assertEquals("分发文件", action.title());
        assertEquals("文件", action.group());
        assertFalse(action.readOnly());
        assertEquals(List.of("path", "fileId", "mode"),
                action.params().stream().map(OpsAction.Param::name).toList());
        assertTrue(action.params().get(0).required());
        assertTrue(action.params().get(1).required());
        assertFalse(action.params().get(2).required());
        assertEquals("file.push", ops.actions().get(ops.actions().size() - 1).kind());

        OpsService.ValidatedAction ok = ops.validateAction("file.push",
                Map.of("path", "/opt/app/conf/app.conf", "fileId", "obf-3", "mode", "0644"));
        assertEquals("0644", ok.params().get("mode"));

        assertThrows(IllegalArgumentException.class, () -> ops.validateAction("file.push",
                Map.of("path", "/etc/../etc/passwd", "fileId", "obf-3")));
        assertThrows(IllegalArgumentException.class, () -> ops.validateAction("file.push",
                Map.of("path", "etc/passwd", "fileId", "obf-3")));
        assertThrows(IllegalArgumentException.class, () -> ops.validateAction("file.push",
                Map.of("path", "/opt/app/", "fileId", "obf-3")));
        assertThrows(IllegalArgumentException.class, () -> ops.validateAction("file.push",
                Map.of("path", "/opt/app/app.conf", "fileId", "bad")));
        assertThrows(IllegalArgumentException.class, () -> ops.validateAction("file.push",
                Map.of("path", "/opt/app/app.conf", "fileId", "obf-3", "mode", "1777")));
    }

    @Test
    void createAndBatchRequireExistingFileAndAttachSnapshot() {
        byte[] content = "listen 8080;".getBytes(StandardCharsets.UTF_8);
        OpsFileRecord rec = ops.saveFile("nginx.conf", content, "ops1");
        assertEquals("obf-1", rec.ref());

        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h1", "file.push", Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()), "改端口"),
                principal("ops1", "ops:exec"), request());

        assertEquals(201, res.getStatusCode().value());
        OpsTask task = (OpsTask) body(res).get("task");
        assertEquals("分发文件", task.title);
        assertEquals(Boolean.FALSE, task.readOnly);
        assertNotNull(task.file, "任务应带文件元信息快照");
        assertEquals(rec.ref(), task.file.ref());
        assertEquals("nginx.conf", task.file.name());
        assertEquals(content.length, task.file.size());
        assertEquals(rec.sha256(), task.file.sha256());
        OpsTask stored = store.get(task.id);
        assertNotNull(stored.file);
        assertEquals(rec.ref(), stored.file.ref());

        ResponseEntity<?> bad = controller.create(new OpsController.CreateTaskRequest(
                "h1", "file.push", Map.of("path", "/opt/app/conf/app.conf", "fileId", "obf-999"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(400, bad.getStatusCode().value());
        assertTrue(String.valueOf(body(bad).get("error")).contains("obf-999"));
        assertEquals(1, store.list(10, null, null, null, null).size(), "引用不存在时不得创建任务");

        ResponseEntity<?> batch = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h1", "h2"), "file.push",
                Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(201, batch.getStatusCode().value());
        List<OpsTask> fileTasks = store.list(10, null, null, "file.push", null);
        assertEquals(3, fileTasks.size());
        for (OpsTask t : fileTasks) {
            assertNotNull(t.file, "批量任务同样要带文件快照");
            assertEquals(rec.ref(), t.file.ref());
            assertEquals(rec.ref(), t.params.get("fileId"));
        }

        ResponseEntity<?> badBatch = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h1", "h2"), "file.push",
                Map.of("path", "/opt/app/conf/app.conf", "fileId", "obf-999"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(400, badBatch.getStatusCode().value());
        assertEquals(3, store.list(10, null, null, "file.push", null).size(), "整批引用无效时不得创建任何任务");

        OpsService bare = new OpsService(store);
        bare.setFileStore(null);
        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> bare.create("h1", "file.push",
                        Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()),
                        "ops1", "10.0.0.1", ""));
        assertTrue(disabled.getMessage().contains("未启用操作文件存储"));
    }

    @Test
    void takeInjectsFileBlobAndIngestResponseCarriesIt() throws Exception {
        byte[] content = "server {\n  listen 8080;\n}\n".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(content);
        OpsFileRecord rec = ops.saveFile("nginx.conf", content, "ops1");
        OpsTask task = ops.create("h1", "file.push",
                Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()),
                "ops1", "10.0.0.1", "改端口");

        OpsTask delivered = ops.take("h1", List.of("file.push"));
        assertNotNull(delivered);
        assertEquals(OpsState.DELIVERED, delivered.state);
        assertNotNull(delivered.fileBlob);
        assertEquals("nginx.conf", delivered.fileBlob.name());
        assertEquals(content.length, delivered.fileBlob.size());
        assertEquals(rec.sha256(), delivered.fileBlob.sha256());
        assertEquals(base64, delivered.fileBlob.content());

        OpsTask stored = store.get(task.id);
        assertEquals(OpsState.DELIVERED, stored.state);
        assertNull(stored.fileBlob, "文件内容不得落任务存储");
        String storedJson = new ObjectMapper().writeValueAsString(stored);
        assertFalse(storedJson.contains("fileBlob"));
        assertFalse(storedJson.contains(base64));

        // 再建一条，经真实上报响应下发
        ops.create("h1", "file.push",
                Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()),
                "ops1", "10.0.0.1", "改端口");
        AgentAuth auth = new AgentAuth(new LegacyConfig.AgentAuth(false, ""));
        RemoteWriteClient writer = new RemoteWriteClient("http://127.0.0.1:1", "/api/v1/write", 1) {
            @Override
            public void write(List<Metric> metrics) {
            }
        };
        IngestController ingest = new IngestController(auth, nodes, new MetricEnricher(), writer);
        ingest.setOps(ops);
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "default";
        p.ip = "10.0.0.1";
        p.metrics = List.of();
        p.capabilities = new ReportPayload.Capabilities();
        p.capabilities.ops = List.of("file.push");

        ResponseEntity<Map<String, Object>> resp = ingest.report("", p);

        assertEquals(200, resp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> command = (Map<String, Object>) resp.getBody().get("ops");
        assertNotNull(command);
        assertEquals("file.push", command.get("kind"));
        OpsFileBlob blob = (OpsFileBlob) command.get("file");
        assertNotNull(blob);
        assertEquals(base64, blob.content());
        assertEquals("nginx.conf", blob.name());
        assertEquals(rec.sha256(), blob.sha256());
    }

    @Test
    void takeFailsTaskWhenFileContentGone() {
        OpsFileRecord rec = ops.saveFile("a.conf", "abc".getBytes(StandardCharsets.UTF_8), "ops1");
        OpsTask task = ops.create("h1", "file.push",
                Map.of("path", "/opt/app/a.conf", "fileId", rec.ref()), "ops1", "", "");
        docs.delete("ops_file_content:" + rec.ref());

        assertNull(ops.take("h1", List.of("file.push")), "内容缺失时不得下发无内容指令");
        OpsTask failed = store.get(task.id);
        assertEquals(OpsState.FAILED, failed.state);
        assertTrue(failed.message.contains("已不存在"));
        assertTrue(failed.message.contains(rec.ref()));
        assertTrue(failed.doneAt > 0);

        OpsTask missing = store.create("h2", "file.push",
                Map.of("path", "/opt/app/a.conf"), "u", "", "");
        assertNull(ops.take("h2", List.of("file.push")));
        OpsTask failed2 = store.get(missing.id);
        assertEquals(OpsState.FAILED, failed2.state);
        assertTrue(failed2.message.contains("缺少文件引用"));

        OpsTask noStore = store.create("h1", "file.push",
                Map.of("path", "/opt/app/a.conf", "fileId", "obf-1"), "u", "", "");
        ops.setFileStore(null);
        assertNull(ops.take("h1", List.of("file.push")));
        OpsTask failed3 = store.get(noStore.id);
        assertEquals(OpsState.FAILED, failed3.state);
        assertTrue(failed3.message.contains("未启用操作文件存储"));
    }

    @Test
    void filePushWriteApprovalAndDangerRules() {
        OpsFileRecord rec = ops.saveFile("app.conf", "x".getBytes(StandardCharsets.UTF_8), "ops1");
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_OPS_WRITE);
        config.set(cfg);

        ResponseEntity<?> pending = controller.create(new OpsController.CreateTaskRequest(
                "h1", "file.push", Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()), "改端口"),
                principal("ops1", "ops:exec"), request());
        assertEquals(202, pending.getStatusCode().value());
        assertEquals(true, body(pending).get("pending"));
        assertTrue(store.list(10, null, null, null, null).isEmpty(), "待审批时不得创建任务");
        ApprovalRequest req = approvals.list(new ApprovalStore.Filter()).get(0);
        assertEquals(ApprovalConfig.ENTRY_OPS_WRITE, req.kind);
        assertEquals("file.push", req.opsKind);
        assertEquals(rec.ref(), req.params.get("fileId"));
        assertEquals("分发文件（写操作） @ h1", req.title);

        ResponseEntity<?> missing = controller.create(new OpsController.CreateTaskRequest(
                "h1", "file.push", Map.of("path", "/opt/app/conf/app.conf", "fileId", "obf-999"), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(400, missing.getStatusCode().value(), "引用无效的请求不应推给审批人");
        assertEquals(1, approvals.list(new ApprovalStore.Filter()).size());

        ResponseEntity<?> approved = approvalController.approve(req.id,
                new ApprovalController.Decision("已核对"), principal("ops2", "approval:approve", "ops:exec"),
                request());
        assertEquals(200, approved.getStatusCode().value());
        ApprovalRequest decided = approvals.get(req.id);
        assertEquals(ApprovalStore.STATE_EXECUTED, decided.state);
        OpsTask task = store.get(decided.taskId);
        assertEquals("file.push", task.kind);
        assertEquals("ops1", task.operator);
        assertEquals("10.9.8.7", task.operatorIP);
        assertNotNull(task.file);
        assertEquals(rec.ref(), task.file.ref());
        assertEquals("app.conf", task.file.name());

        // 危险路径：即使不在审批范围清单，也强制进审批
        ApprovalConfig cfg2 = ApprovalConfig.defaultConfig();
        cfg2.enabled = true;
        cfg2.requireFor = List.of(ApprovalConfig.ENTRY_DEFENSE);
        config.set(cfg2);
        ResponseEntity<?> danger = controller.create(new OpsController.CreateTaskRequest(
                "h1", "file.push",
                Map.of("path", "/etc/systemd/system/evil.service", "fileId", rec.ref()), ""),
                principal("ops1", "ops:exec"), request());
        assertEquals(202, danger.getStatusCode().value());
        assertTrue(String.valueOf(body(danger).get("message")).contains("危险参数"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) body(danger).get("danger");
        assertTrue(findings.stream().anyMatch(f -> "push-persistence-dir".equals(f.get("rule"))));
        assertTrue(audit.list(20, null, "ops").stream()
                .anyMatch(e -> "danger-param".equals(e.action)));
    }

    @Test
    void checkSupportPointsToFileGuardConfig() {
        register("h3");
        ops.saveCaps("h3", List.of("svc.status"));
        OpsFileRecord rec = ops.saveFile("app.conf", "x".getBytes(StandardCharsets.UTF_8), "ops1");

        ResponseEntity<?> res = controller.create(new OpsController.CreateTaskRequest(
                "h3", "file.push", Map.of("path", "/opt/app/conf/app.conf", "fileId", rec.ref()), ""),
                principal("ops1", "ops:exec"), request());

        assertEquals(409, res.getStatusCode().value());
        String err = String.valueOf(body(res).get("error"));
        assertTrue(err.contains("guards.ops.file"));
        assertTrue(err.contains("dirs"));
    }
}
