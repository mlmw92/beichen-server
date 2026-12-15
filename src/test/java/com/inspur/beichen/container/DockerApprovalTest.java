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
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Docker 写操作接入双人复核：开启审批时不直连 daemon，批准后由 Server 执行。 */
class DockerApprovalTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private ApprovalStore approvals;
    private ApprovalConfigStore config;
    private AuditStore audit;
    private DockerController controller;
    private ApprovalController approvalController;
    private HttpServer daemon;
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        daemon = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        daemon.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        daemon.start();

        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        ReportPayload p = new ReportPayload();
        p.node = "web-01";
        p.group = "default";
        p.ip = "10.0.0.1";
        ReportPayload.DockerEndpoint ep = new ReportPayload.DockerEndpoint();
        ep.node = "web-01";
        ep.name = "local-docker";
        ep.addr = "tcp://127.0.0.1:" + daemon.getAddress().getPort();
        ep.reachable = true;
        p.dockerEndpoints = List.of(ep);
        nodes.register(p);

        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        config = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        DockerService service = new DockerService(nodes);
        ApprovalGate gate = new ApprovalGate(approvals, config, audit);
        controller = new DockerController(nodes, service, gate, audit);
        ApprovalExecutor executor = new ApprovalExecutor(null, nodes, null, null, service);
        approvalController = new ApprovalController(approvals, config, executor, nodes, audit);
    }

    private void enableApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(ApprovalConfig.ENTRY_DOCKER_WRITE);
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
    void writeRequiresApprovalAndDoesNotCallDaemon() {
        enableApproval();
        ResponseEntity<?> res = controller.stop("web-1", "web-01", "local-docker", "20", "排障",
                principal("ops1", "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/stop"));
        assertEquals(202, res.getStatusCode().value());
        assertEquals(true, body(res).get("pending"));
        assertTrue(requests.isEmpty(), "进入审批后不得直连 daemon");

        List<ApprovalRequest> pending = approvals.list(new ApprovalStore.Filter().state(ApprovalStore.STATE_PENDING));
        assertEquals(1, pending.size());
        ApprovalRequest req = pending.get(0);
        assertEquals(ApprovalConfig.ENTRY_DOCKER_WRITE, req.kind);
        assertEquals("web-01", req.node);
        assertEquals("排障", req.reason);
        assertEquals("停止容器 web-1 @web-01/local-docker", req.title);
        assertEquals("stop", req.params.get("action"));
        assertEquals("web-01", req.params.get("node"));
        assertEquals("local-docker", req.params.get("endpoint"));
        assertEquals("web-1", req.params.get("id"));
        assertEquals("20", req.params.get("timeout"));
    }

    @Test
    void approverNeedsDockerWriteAndApprovalExecutes() {
        enableApproval();
        ResponseEntity<?> res = controller.restart("web-1", "web-01", "local-docker", null, "发布",
                principal("ops1", "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/restart"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        assertNotNull(id);

        ResponseEntity<?> denied = approvalController.approve(id, null,
                principal("ops2", "approval:approve"), request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(403, denied.getStatusCode().value());
        assertTrue(requests.isEmpty());

        ResponseEntity<?> ok = approvalController.approve(id, null,
                principal("ops2", "approval:approve", "docker:write"),
                request("POST", "/api/v1/approvals/" + id + "/approve"));
        assertEquals(200, ok.getStatusCode().value());
        assertNull(body(ok).get("error"));
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).contains("POST /containers/web-1/restart?t=10"));
        ApprovalRequest executed = approvals.get(id);
        assertEquals(ApprovalStore.STATE_EXECUTED, executed.state);
        assertTrue(executed.taskId.startsWith("docker-"));
    }

    @Test
    void approvalDisabledWritesDirectly() {
        ResponseEntity<?> res = controller.remove("web-1", "web-01", "local-docker", "true", null,
                principal("ops1", "docker:write"),
                request("DELETE", "/api/v1/container/docker/containers/web-1"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).contains("DELETE /containers/web-1?force=true"));
    }

    @Test
    void approvedExecutionFailsWhenEndpointGone() {
        enableApproval();
        ResponseEntity<?> res = controller.removeImage("img-1", "web-01", "local-docker", "false", null,
                principal("ops1", "docker:write"),
                request("DELETE", "/api/v1/container/docker/images/img-1"));
        String id = (String) ((Map<?, ?>) body(res).get("approval")).get("id");
        // 审批单落库后端点名变更/消失，批准时应明确失败而不是拿猜测地址执行
        ApprovalRequest stored = approvals.get(id);
        stored.params.put("endpoint", "gone-docker");
        ApprovalExecutor executor = new ApprovalExecutor(null, null, null, null,
                new DockerService(new NodeRegistry(new NodeStore() {
                    @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
                    @Override public void upsert(com.inspur.beichen.node.Node node) { }
                    @Override public void flushHeartbeats(List<Heartbeat> states) { }
                })));
        IllegalStateException err = assertThrows(IllegalStateException.class,
                () -> executor.execute(stored));
        assertTrue(err.getMessage().contains("Docker 端点不存在"));
    }
}
