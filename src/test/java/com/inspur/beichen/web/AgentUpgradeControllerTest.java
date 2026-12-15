package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.TestDb;
import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalController;
import com.inspur.beichen.approval.ApprovalExecutor;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.AgentUpgradeService;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.node.NodeUpgradeController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 节点 Agent 升级接口：CDN 摘要校验、审批门禁、批量明细与资源范围。 */
class AgentUpgradeControllerTest {

    @TempDir
    Path tmp;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private NodeRegistry nodes;
    private AgentUpgradeService upgrade;
    private ApprovalStore approvals;
    private ApprovalConfigStore configStore;
    private ApprovalController approvalController;
    private NodeUpgradeController controller;
    private String amd64Sha;

    @BeforeEach
    void setUp() throws Exception {
        Path bin = tmp.resolve("dist/agent/linux/amd64/agent");
        Files.createDirectories(bin.getParent());
        byte[] content = "agent-binary-amd64".getBytes(StandardCharsets.UTF_8);
        Files.write(bin, content);
        amd64Sha = sha256(content);

        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        }, now::get);
        register("web-01", "g1", "amd64");
        register("db-01", "g2", "amd64");
        register("arm-01", "g1", "arm64");

        upgrade = new AgentUpgradeService(nodes, tmp.resolve("dist"), "v2");
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        configStore = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        AuditStore audit = new AuditStore(TestDb.newJdbc(), null, "");
        ApprovalGate gate = new ApprovalGate(approvals, configStore, audit);
        ApprovalExecutor executor = new ApprovalExecutor(null, nodes, null, upgrade);
        approvalController = new ApprovalController(approvals, configStore, executor, nodes, audit);
        controller = new NodeUpgradeController(nodes, upgrade, gate);
    }

    private void register(String host, String group, String arch) {
        ReportPayload p = new ReportPayload();
        p.node = host;
        p.group = group;
        p.arch = arch;
        p.ip = "10.0.0.1";
        nodes.register(p);
    }

    private void enableApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        configStore.set(cfg);
    }

    private static AuthPrincipal principal(String user, boolean global, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms),
                global ? Scope.global() : Scope.restricted(List.of("g1")), 0);
    }

    private static MockHttpServletRequest request(String path) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
        r.setRequestURI(path);
        r.setRemoteAddr("10.1.2.3:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    @Test
    void missingNodeAndMissingBinaryAreRejected() {
        ResponseEntity<?> missing = controller.upgradeNode("ghost", principal("ops", true, "agent:upgrade"),
                request("/api/v1/nodes/ghost/upgrade"));
        assertEquals(404, missing.getStatusCode().value());

        enableApproval();
        ResponseEntity<?> noBinary = controller.upgradeNode("arm-01", principal("ops", true, "agent:upgrade"),
                request("/api/v1/nodes/arm-01/upgrade"));
        assertEquals(400, noBinary.getStatusCode().value());
        assertTrue(String.valueOf(body(noBinary).get("error")).contains("CDN 中没有该架构的 agent 二进制"));
        assertTrue(approvals.list(new ApprovalStore.Filter()).isEmpty(), "注定失败的动作不应推给审批人");
    }

    @Test
    void approvalFlowQueuesOnlyAfterApproval() {
        enableApproval();
        ResponseEntity<?> res = controller.upgradeNode("web-01", principal("req", true, "agent:upgrade"),
                request("/api/v1/nodes/web-01/upgrade"));
        assertEquals(202, res.getStatusCode().value());
        assertEquals(Boolean.TRUE, body(res).get("pending"));
        assertFalse(nodes.consumeUpgrade("web-01", "v1", "old-sha"), "批准前不应下发升级指令");

        ApprovalRequestView view = pendingView();
        assertEquals("agent:upgrade", view.kind());
        assertEquals("web-01", view.node());
        assertEquals("amd64", view.extra().get("arch"));
        assertEquals(amd64Sha, view.extra().get("targetSHA"));
        assertEquals("升级 Agent @ web-01", view.title());

        ResponseEntity<?> approved = approvalController.approve(view.id(),
                new ApprovalController.Decision("同意"), principal("appr", true,
                        "approval:approve", "agent:upgrade"),
                request("/api/v1/approvals/" + view.id() + "/approve"));
        assertEquals(200, approved.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> approval = (Map<String, Object>) body(approved).get("approval");
        assertEquals("executed", approval.get("state"));
        assertEquals("agent-upgrade:1", approval.get("taskId"));
        assertTrue(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
        assertFalse(nodes.consumeUpgrade("web-01", "v2", amd64Sha));
    }

    @Test
    void directUpgradeQueuesWhenApprovalDisabled() {
        ResponseEntity<?> res = controller.upgradeNode("db-01", principal("ops", true, "agent:upgrade"),
                request("/api/v1/nodes/db-01/upgrade"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals("ok", body(res).get("status"));
        assertTrue(nodes.consumeUpgrade("db-01", "v1", "old-sha"));
    }

    @Test
    void batchReportsQueuedAndSkippedDetails() {
        ResponseEntity<?> res = controller.upgradeBatch(
                new NodeUpgradeController.BatchRequest(List.of("web-01", "arm-01", "ghost")),
                principal("ops", true, "agent:upgrade"),
                request("/api/v1/nodes/upgrade"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals(1, body(res).get("queued"));
        assertEquals(2, body(res).get("skipped"));
        @SuppressWarnings("unchecked")
        List<Map<String, String>> details = (List<Map<String, String>>) body(res).get("details");
        assertEquals("queued", details.get(0).get("status"));
        assertEquals("no_binary", details.get(1).get("status"));
        assertEquals("arm64", details.get(1).get("arch"));
        assertEquals("not_found", details.get(2).get("status"));
        assertTrue(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
    }

    @Test
    void batchApprovalCoversAllNodesAndSkipsMissingBinaryOnExecute() {
        enableApproval();
        ResponseEntity<?> res = controller.upgradeBatch(
                new NodeUpgradeController.BatchRequest(List.of("web-01", "arm-01")),
                principal("req", true, "agent:upgrade"),
                request("/api/v1/nodes/upgrade"));
        assertEquals(202, res.getStatusCode().value());
        ApprovalRequestView view = pendingView();
        assertEquals("agent:upgrade", view.kind());
        assertEquals(List.of("web-01", "arm-01"), view.nodes());
        assertEquals("批量升级 Agent @ 2 个节点", view.title());

        ResponseEntity<?> approved = approvalController.approve(view.id(),
                new ApprovalController.Decision("同意"), principal("appr", true,
                        "approval:approve", "agent:upgrade"),
                request("/api/v1/approvals/" + view.id() + "/approve"));
        assertEquals(200, approved.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> approval = (Map<String, Object>) body(approved).get("approval");
        assertEquals("executed", approval.get("state"));
        assertEquals("agent-upgrade:1", approval.get("taskId"), "缺少二进制的节点执行时跳过");
        assertTrue(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
        assertFalse(nodes.consumeUpgrade("arm-01", "v1", "old-sha"));
    }

    @Test
    void restrictedScopeRejectsOutOfScopeNodes() {
        ResponseEntity<?> single = controller.upgradeNode("db-01", principal("ops", false, "agent:upgrade"),
                request("/api/v1/nodes/db-01/upgrade"));
        assertEquals(403, single.getStatusCode().value());

        ResponseEntity<?> batch = controller.upgradeBatch(
                new NodeUpgradeController.BatchRequest(List.of("web-01", "db-01")),
                principal("ops", false, "agent:upgrade"),
                request("/api/v1/nodes/upgrade"));
        assertEquals(403, batch.getStatusCode().value());
        assertTrue(String.valueOf(body(batch).get("error")).contains("部分节点不在您的资源范围内"));
        assertEquals(List.of("g2"), body(batch).get("groups"));
        assertFalse(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
    }

    @Test
    void batchRequiresNonEmptyNames() {
        ResponseEntity<?> empty = controller.upgradeBatch(
                new NodeUpgradeController.BatchRequest(List.of()),
                principal("ops", true, "agent:upgrade"),
                request("/api/v1/nodes/upgrade"));
        assertEquals(400, empty.getStatusCode().value());
    }

    @Test
    void endpointsRequireAgentUpgradePermission() throws Exception {
        RequirePermission single = NodeUpgradeController.class
                .getMethod("upgradeNode", String.class, AuthPrincipal.class,
                        jakarta.servlet.http.HttpServletRequest.class)
                .getAnnotation(RequirePermission.class);
        assertNotNull(single);
        assertEquals("agent:upgrade", single.value());

        RequirePermission batch = NodeUpgradeController.class
                .getMethod("upgradeBatch", NodeUpgradeController.BatchRequest.class,
                        AuthPrincipal.class, jakarta.servlet.http.HttpServletRequest.class)
                .getAnnotation(RequirePermission.class);
        assertNotNull(batch);
        assertEquals("agent:upgrade", batch.value());
    }

    private ApprovalRequestView pendingView() {
        List<ApprovalRequestView> list = approvals.list(new ApprovalStore.Filter().state("pending"))
                .stream().map(r -> new ApprovalRequestView(r.id, r.kind, r.node, r.nodes, r.title, r.extra))
                .toList();
        assertEquals(1, list.size());
        return list.get(0);
    }

    private record ApprovalRequestView(String id, String kind, String node, List<String> nodes,
                                       String title, Map<String, String> extra) {
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
