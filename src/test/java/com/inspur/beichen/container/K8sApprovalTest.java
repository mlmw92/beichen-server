package com.inspur.beichen.container;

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
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** K8s 写操作接入双人复核：开启审批时不直连 apiserver，批准后由 Server 执行。 */
class K8sApprovalTest {

    @TempDir
    Path tmp;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private ApprovalStore approvals;
    private ApprovalConfigStore config;
    private AuditStore audit;
    private K8sService service;
    private K8sController controller;
    private ApprovalController approvalController;
    private HttpServer apiserver;
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        apiserver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        apiserver.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] out = "{}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        apiserver.start();

        Path file = tmp.resolve("k8s-live.yaml");
        Files.writeString(file, "clusters:\n  - name: k3s-dev\n    apiServer: \"http://127.0.0.1:"
                + apiserver.getAddress().getPort() + "\"\n");
        service = new K8sService(new K8sLiveConfig(file));

        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        ApprovalGate gate = new ApprovalGate(approvals, config, audit);
        controller = new K8sController(nodes, service, null, gate, audit);
        ApprovalExecutor executor = new ApprovalExecutor(null, nodes, null, null, null, service);
        approvalController = new ApprovalController(approvals, config, executor, nodes, audit);
    }

    @AfterEach
    void tearDown() {
        apiserver.stop(0);
    }

    private void enableApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_OPS_WRITE);
        config.set(cfg);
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

    @Test
    void restartRequiresApprovalAndDoesNotCallApiServer() {
        enableApproval();
        ResponseEntity<?> res = controller.restart("k3s-dev", "default", "Deployment", "web", "排障",
                principal("ops1", "container:write"),
                request("POST", "/api/v1/container/k8s/live/k3s-dev/restart"));
        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(requests.isEmpty(), "进入审批后不得直连 apiserver");

        List<ApprovalRequest> pending = approvals.list(new ApprovalStore.Filter().state(ApprovalStore.STATE_PENDING));
        assertEquals(1, pending.size());
        ApprovalRequest req = pending.get(0);
        assertEquals(ApprovalConfig.ENTRY_OPS_WRITE, req.kind);
        assertEquals("container.restart", req.opsKind);
        assertEquals("排障", req.reason);
        assertEquals("重启工作负载 Deployment/web @k3s-dev", req.title);
        assertEquals("k3s-dev", req.params.get("cluster"));
        assertEquals("default", req.params.get("namespace"));
        assertEquals("Deployment", req.params.get("kind"));
        assertEquals("web", req.params.get("name"));
        assertNull(req.params.get("replicas"));
    }

    @Test
    void approverNeedsOpsExecAndApprovalExecutesRestart() {
        enableApproval();
        ResponseEntity<?> res = controller.restart("k3s-dev", "default", "Deployment", "web", null,
                principal("ops1", "container:write"),
                request("POST", "/api/v1/container/k8s/live/k3s-dev/restart"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        assertNotNull(id);

        ResponseEntity<?> denied = approvalController.approve(id, null,
                principal("ops2", "approval:approve"), request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(403, denied.getStatusCode().value());
        assertTrue(requests.isEmpty());

        ResponseEntity<?> ok = approvalController.approve(id, null,
                principal("ops2", "approval:approve", "ops:exec"),
                request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(200, ok.getStatusCode().value());
        assertNull(body(ok).get("error"));
        assertEquals(List.of("PATCH /apis/apps/v1/namespaces/default/deployments/web"), requests);
        ApprovalRequest executed = approvals.get(id);
        assertEquals(ApprovalStore.STATE_EXECUTED, executed.state);
        assertTrue(executed.taskId.startsWith("k8s-"));
    }

    @Test
    void scaleApprovalCarriesReplicasAndPatchesScale() {
        enableApproval();
        ResponseEntity<?> res = controller.scale("k3s-dev", "default", "StatefulSet", "db", "3", null,
                principal("ops1", "container:write"),
                request("POST", "/api/v1/container/k8s/live/k3s-dev/scale"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        ApprovalRequest req = approvals.get(id);
        assertEquals("调整副本数 StatefulSet/db → 3 @k3s-dev", req.title);
        assertEquals("3", req.params.get("replicas"));

        ResponseEntity<?> ok = approvalController.approve(id, null,
                principal("ops2", "approval:approve", "ops:exec"),
                request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(List.of("PATCH /apis/apps/v1/namespaces/default/statefulsets/db/scale"), requests);
    }

    @Test
    void deletePodApprovalDeletes() {
        enableApproval();
        ResponseEntity<?> res = controller.deletePod("k3s-dev", "default", "web-1", "卡死",
                principal("ops1", "container:write"),
                request("DELETE", "/api/v1/container/k8s/live/k3s-dev/pod"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        ApprovalRequest req = approvals.get(id);
        assertEquals("删除 Pod web-1 @k3s-dev", req.title);
        assertEquals("卡死", req.reason);
        assertEquals("web-1", req.params.get("name"));
        assertNull(req.params.get("kind"));

        ResponseEntity<?> ok = approvalController.approve(id, null,
                principal("ops2", "approval:approve", "ops:exec"),
                request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(List.of("DELETE /api/v1/namespaces/default/pods/web-1"), requests);
    }

    @Test
    void approvalDisabledWritesDirectly() {
        ResponseEntity<?> res = controller.restart("k3s-dev", "default", "Deployment", "web", null,
                principal("ops1", "container:write"),
                request("POST", "/api/v1/container/k8s/live/k3s-dev/restart"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals(List.of("PATCH /apis/apps/v1/namespaces/default/deployments/web"), requests);
    }

    @Test
    void approvedExecutionFailsWhenClusterGone() {
        enableApproval();
        ResponseEntity<?> res = controller.restart("k3s-dev", "default", "Deployment", "web", null,
                principal("ops1", "container:write"),
                request("POST", "/api/v1/container/k8s/live/k3s-dev/restart"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        ApprovalRequest stored = approvals.get(id);
        stored.params.put("cluster", "gone");
        ApprovalExecutor executor = new ApprovalExecutor(null, null, null, null, null, service);
        K8sProxyException err = assertThrows(K8sProxyException.class, () -> executor.execute(stored));
        assertTrue(err.getMessage().contains("未在"));
        assertTrue(requests.isEmpty());
    }
}
