package com.inspur.beichen.upgrade;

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
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 系统升级接口：权限点、503/400/500 契约、审批门禁与归档删除。 */
class UpgradeControllerTest {

    @TempDir
    Path tmp;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private ApprovalStore approvals;
    private ApprovalConfigStore approvalConfig;
    private AuditStore audit;
    private ApprovalGate gate;
    private ApprovalController approvalController;
    private UpgradeManager manager;
    private UpgradeController controller;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        approvalConfig = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        gate = new ApprovalGate(approvals, approvalConfig, audit);
        manager = newManager("1.0.0", true);
        controller = new UpgradeController(manager, gate);
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        approvalController = new ApprovalController(approvals, approvalConfig,
                new ApprovalExecutor(null, nodes, null, null, null, null, manager), nodes, audit);
    }

    private UpgradeManager newManager(String currentVersion, boolean enabled) {
        if (!enabled) {
            return UpgradeManager.disabled();
        }
        UpgradeManager m = new UpgradeManager(new UpgradeManager.Config(
                tmp.resolve("upgrades"), tmp.resolve("bin"), tmp.resolve("web"),
                tmp.resolve("agent-dist"), tmp.resolve("deploy/agent-install.sh"),
                3, true, "monitor-server.service", currentVersion,
                tmp.resolve("server.yaml"), List.of()));
        m.setRestarter(() -> { });
        return m;
    }

    private static byte[] webOnlyPackage(String version) throws IOException {
        Map<String, Object> comp = new LinkedHashMap<>();
        comp.put("name", "web");
        comp.put("source", "web");
        comp.put("action", "sync_dir");
        Map<String, Object> mf = new LinkedHashMap<>();
        mf.put("version", version);
        mf.put("notes", "web only");
        mf.put("components", List.of(comp));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            byte[] manifest = new ObjectMapper().writeValueAsBytes(mf);
            TarArchiveEntry me = new TarArchiveEntry("manifest.json");
            me.setSize(manifest.length);
            tar.putArchiveEntry(me);
            tar.write(manifest);
            tar.closeArchiveEntry();
            byte[] html = ("<html>" + version + "</html>").getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry he = new TarArchiveEntry("web/index.html");
            he.setSize(html.length);
            tar.putArchiveEntry(he);
            tar.write(html);
            tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    private static MockMultipartFile file(String version) throws IOException {
        return new MockMultipartFile("file", "beichen-" + version + "-upgrade.tar.gz",
                "application/gzip", webOnlyPackage(version));
    }

    private static AuthPrincipal principal(String user, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms), Scope.global(), 0);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, path);
        r.setRequestURI(path);
        r.setRemoteAddr("10.9.8.7:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    private void enableUpgradeApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_SYSTEM_UPGRADE);
        approvalConfig.set(cfg);
    }

    @Test
    void allEndpointsRequireSystemUpgradePermission() throws Exception {
        record Method(String name, Class<?>[] params) {
        }
        List<Method> methods = List.of(
                new Method("upload", new Class<?>[]{MultipartFile.class}),
                new Method("current", new Class<?>[]{}),
                new Method("apply", new Class<?>[]{String.class, AuthPrincipal.class, HttpServletRequest.class}),
                new Method("history", new Class<?>[]{}),
                new Method("archive", new Class<?>[]{}),
                new Method("deleteArchive", new Class<?>[]{UpgradeController.VersionRequest.class}),
                new Method("rollbackTo", new Class<?>[]{UpgradeController.RollbackRequest.class,
                        AuthPrincipal.class, HttpServletRequest.class}));
        for (Method m : methods) {
            RequirePermission rp = UpgradeController.class.getMethod(m.name(), m.params())
                    .getAnnotation(RequirePermission.class);
            assertNotNull(rp, m.name() + " 缺少权限注解");
            assertEquals("system:upgrade", rp.value(), m.name());
        }
    }

    @Test
    void disabledManagerReturns503AndEmptyReadShapes() throws Exception {
        UpgradeController disabled = new UpgradeController(UpgradeManager.disabled(), gate);
        assertEquals(503, disabled.upload(file("1.1.0")).getStatusCode().value());
        assertEquals("升级功能未启用", body(disabled.upload(file("1.1.0"))).get("error"));

        ResponseEntity<?> current = disabled.current();
        assertEquals(200, current.getStatusCode().value());
        assertTrue(body(current).containsKey("current"));
        assertNull(body(current).get("current"));

        assertEquals(List.of(), body(disabled.history()).get("history"));
        assertEquals(List.of(), body(disabled.archive()).get("versions"));
        assertEquals(503, disabled.apply("web", principal("u", "system:upgrade"), request("POST", "/apply"))
                .getStatusCode().value());
        assertEquals(503, disabled.deleteArchive(new UpgradeController.VersionRequest("1.1.0"))
                .getStatusCode().value());
        assertEquals(503, disabled.rollbackTo(new UpgradeController.RollbackRequest("1.1.0", "web"),
                principal("u", "system:upgrade"), request("POST", "/rollback")).getStatusCode().value());
    }

    @Test
    void uploadCurrentArchiveHistoryFlowAndBadPackage() throws Exception {
        ResponseEntity<?> uploaded = controller.upload(file("1.1.0"));
        assertEquals(200, uploaded.getStatusCode().value());
        UpgradeTask task = (UpgradeTask) uploaded.getBody();
        assertEquals("1.1.0", task.version);
        assertEquals("pending", task.status);

        UpgradeTask current = (UpgradeTask) body(controller.current()).get("current");
        assertEquals(task.id, current.id);
        assertTrue(body(controller.history()).get("history") instanceof List<?> l && l.isEmpty());
        List<?> versions = (List<?>) body(controller.archive()).get("versions");
        assertEquals(1, versions.size());
        assertEquals("1.1.0", ((UpgradeArchiveEntry) versions.get(0)).version);

        ResponseEntity<?> bad = controller.upload(new MockMultipartFile("file", "bad.tar.gz",
                "application/gzip", "not-a-tar".getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, bad.getStatusCode().value());
        assertTrue(String.valueOf(body(bad).get("error")).contains("解压失败"));

        ResponseEntity<?> missing = controller.upload(null);
        assertEquals(400, missing.getStatusCode().value());
        assertTrue(String.valueOf(body(missing).get("error")).contains("file"));
    }

    @Test
    void applyWithoutApprovalRunsAndReturns500WithTaskOnFailure() throws Exception {
        controller.upload(file("1.1.0"));
        ResponseEntity<?> ok = controller.apply("alice", principal("alice", "system:upgrade"),
                request("POST", "/api/v1/system/upgrade/apply"));
        assertEquals(200, ok.getStatusCode().value());
        UpgradeTask task = (UpgradeTask) ok.getBody();
        assertEquals("success", task.status);
        assertEquals("alice", manager.history().get(0).operator);

        UpgradeController empty = new UpgradeController(newManager("1.0.0", true), gate);
        ResponseEntity<?> failed = empty.apply(null, principal("bob", "system:upgrade"),
                request("POST", "/api/v1/system/upgrade/apply"));
        assertEquals(500, failed.getStatusCode().value());
        assertTrue(body(failed).containsKey("task"));
        assertNull(body(failed).get("task"));
        assertEquals("没有待应用的升级包，请先上传", body(failed).get("error"));
    }

    @Test
    void applyRequiresApprovalThenApprovedExecutionRunsAsRequester() throws Exception {
        enableUpgradeApproval();
        UpgradeTask uploaded = (UpgradeTask) controller.upload(file("1.1.0")).getBody();
        AuthPrincipal ops = principal("ops1", "system:upgrade");
        ResponseEntity<?> pending = controller.apply("alice", ops,
                request("POST", "/api/v1/system/upgrade/apply"));
        assertEquals(202, pending.getStatusCode().value());
        assertEquals(true, body(pending).get("pending"));

        List<ApprovalRequest> list = approvals.list(new ApprovalStore.Filter().state(ApprovalStore.STATE_PENDING));
        assertEquals(1, list.size());
        ApprovalRequest req = list.get(0);
        assertEquals(ApprovalConfig.ENTRY_SYSTEM_UPGRADE, req.kind);
        assertEquals("应用系统升级（当前 0.1.0-SNAPSHOT）", req.title);
        assertEquals("0.1.0-SNAPSHOT", req.extra.get("current"));
        assertEquals("1.1.0", req.extra.get("archive"));
        assertEquals("true", req.extra.get("apply"));
        assertEquals("ops1", req.requester);
        assertEquals("pending", manager.current().status, "待审批期间不得应用升级");

        ResponseEntity<?> approved = approvalController.approve(req.id, null,
                principal("approver", "approval:approve", "system:upgrade"),
                request("POST", "/api/v1/approvals/" + req.id + "/approve"));
        assertEquals(200, approved.getStatusCode().value());
        assertNull(body(approved).get("error"));
        assertEquals(ApprovalStore.STATE_EXECUTED, approvals.get(req.id).state);
        assertEquals("success", manager.current().status);
        assertEquals("ops1", manager.history().get(0).operator, "执行身份是申请人");
        assertEquals(uploaded.id, manager.history().get(0).id);
        assertEquals(uploaded.id, approvals.get(req.id).taskId);
    }

    @Test
    void rollbackToValidationApprovalAndOperatorDefault() throws Exception {
        controller.upload(file("1.1.0"));
        ResponseEntity<?> ok = controller.rollbackTo(
                new UpgradeController.RollbackRequest("1.1.0", null),
                principal("alice", "system:upgrade"), request("POST", "/api/v1/system/upgrade/rollback-to"));
        assertEquals(200, ok.getStatusCode().value());
        UpgradeTask task = (UpgradeTask) ok.getBody();
        assertTrue(task.id.startsWith("rb-"));
        assertEquals("web", manager.history().get(0).operator);
        assertEquals("rollback_to", manager.history().get(0).action);

        ResponseEntity<?> unknown = controller.rollbackTo(
                new UpgradeController.RollbackRequest("9.9.9", "web"),
                principal("alice", "system:upgrade"), request("POST", "/api/v1/system/upgrade/rollback-to"));
        assertEquals(400, unknown.getStatusCode().value());
        assertTrue(body(unknown).containsKey("task"));
        assertNull(body(unknown).get("task"));
        assertTrue(String.valueOf(body(unknown).get("error")).contains("未找到版本"));

        ResponseEntity<?> missingVersion = controller.rollbackTo(
                new UpgradeController.RollbackRequest("", "web"),
                principal("alice", "system:upgrade"), request("POST", "/api/v1/system/upgrade/rollback-to"));
        assertEquals(400, missingVersion.getStatusCode().value());
        assertEquals("缺少 version 参数", body(missingVersion).get("error"));

        ResponseEntity<?> noBody = controller.rollbackTo(null,
                principal("alice", "system:upgrade"), request("POST", "/api/v1/system/upgrade/rollback-to"));
        assertEquals(400, noBody.getStatusCode().value());
        assertTrue(String.valueOf(body(noBody).get("error")).startsWith("请求体解析失败"));

        enableUpgradeApproval();
        ResponseEntity<?> pending = controller.rollbackTo(
                new UpgradeController.RollbackRequest("1.1.0", "bob"),
                principal("ops2", "system:upgrade"), request("POST", "/api/v1/system/upgrade/rollback-to"));
        assertEquals(202, pending.getStatusCode().value());
        ApprovalRequest req = approvals.list(new ApprovalStore.Filter().state(ApprovalStore.STATE_PENDING)).get(0);
        assertEquals("回退系统到 1.1.0", req.title);
        assertEquals("1.1.0", req.extra.get("version"));
        assertEquals("true", req.extra.get("rollback"));
        assertEquals("0.1.0-SNAPSHOT", req.extra.get("current"));
    }

    @Test
    void archiveDeleteValidatesAndReturnsRemainingVersions() throws Exception {
        controller.upload(file("1.1.0"));
        controller.upload(file("1.2.0"));

        ResponseEntity<?> missing = controller.deleteArchive(new UpgradeController.VersionRequest(""));
        assertEquals(400, missing.getStatusCode().value());
        assertEquals("缺少 version 参数", body(missing).get("error"));

        ResponseEntity<?> noBody = controller.deleteArchive(null);
        assertEquals(400, noBody.getStatusCode().value());
        assertTrue(String.valueOf(body(noBody).get("error")).startsWith("请求体解析失败"));

        ResponseEntity<?> unknown = controller.deleteArchive(new UpgradeController.VersionRequest("9.9.9"));
        assertEquals(400, unknown.getStatusCode().value());
        assertTrue(String.valueOf(body(unknown).get("error")).contains("未找到版本"));

        ResponseEntity<?> deleted = controller.deleteArchive(new UpgradeController.VersionRequest("1.1.0"));
        assertEquals(200, deleted.getStatusCode().value());
        List<?> versions = (List<?>) body(deleted).get("versions");
        assertEquals(1, versions.size());
        assertEquals("1.2.0", ((UpgradeArchiveEntry) versions.get(0)).version);
    }
}
