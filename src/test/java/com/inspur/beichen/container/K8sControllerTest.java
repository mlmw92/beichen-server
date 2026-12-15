package com.inspur.beichen.container;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** Kubernetes 管理面：集群聚合、直连查询参数校验与写操作审计。 */
class K8sControllerTest {

    @TempDir
    Path tmp;

    private NodeRegistry nodes;
    private AuditStore audit;
    private HttpServer apiserver;
    private HttpServer vm;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile String apiserverBody = "{\"items\":[]}";
    private volatile int apiserverStatus = 200;
    private K8sService service;

    @BeforeEach
    void setUp() throws Exception {
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        apiserver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        apiserver.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] out = apiserverBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(apiserverStatus, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
            exchange.close();
        });
        apiserver.start();

        vm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vm.createContext("/", exchange -> {
            byte[] out = """
                    {"status":"success","data":{"resultType":"vector","result":[
                      {"metric":{"node":"web-01","instance":"k1"},"value":[1700000000,"1"]}
                    ]}}""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
            exchange.close();
        });
        vm.start();

        Path file = tmp.resolve("k8s-live.yaml");
        Files.writeString(file, """
                clusters:
                - name: zeta
                  apiServer: "http://127.0.0.1:%d"
                - name: alpha
                  apiServer: "http://127.0.0.1:%d"
                  token: tk-secret
                """.formatted(apiserver.getAddress().getPort(), apiserver.getAddress().getPort()));
        service = new K8sService(new K8sLiveConfig(file));
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        register("web-01", "g1", "k1", "集群一");
        register("db-01", "g2", "k2", "集群二");
    }

    @AfterEach
    void tearDown() {
        apiserver.stop(0);
        vm.stop(0);
    }

    private void register(String host, String group, String instance, String name) {
        ReportPayload p = new ReportPayload();
        p.node = host;
        p.group = group;
        p.ip = "10.0.0.1";
        ReportPayload.K8sInstance ki = new ReportPayload.K8sInstance();
        ki.node = host;
        ki.instance = instance;
        ki.name = name;
        ki.version = "v1.30";
        ki.group = group;
        ki.up = false;
        p.k8sInstances = List.of(ki);
        nodes.register(p);
    }

    private K8sController controller(K8sService svc) {
        VmQueryClient vmClient = new VmQueryClient("http://127.0.0.1:" + vm.getAddress().getPort(),
                "/api/v1/query", "/api/v1/query_range", 5);
        return new K8sController(nodes, svc, vmClient, null, audit);
    }

    private static AuthPrincipal principal(String user, boolean global, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms),
                global ? Scope.global() : Scope.restricted(List.of("g1")), 0);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, path);
        r.setRequestURI(path);
        r.setRemoteAddr("10.1.2.3:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    @Test
    void clustersAreScopedSortedAndCarryOnlineStatus() {
        K8sController c = controller(service);
        ResponseEntity<?> res = c.clusters(principal("u", false, "container:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) body(res).get("clusters");
        assertEquals(1, list.size());
        assertEquals("web-01", list.get(0).get("node"));
        assertEquals("k1", list.get(0).get("instance"));
        assertEquals("集群一", list.get(0).get("name"));
        assertEquals("v1.30", list.get(0).get("version"));
        assertEquals(true, list.get(0).get("up"));

        ResponseEntity<?> all = c.clusters(principal("u", true, "container:read"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> allList = (List<Map<String, Object>>) body(all).get("clusters");
        assertEquals(2, allList.size());
        assertEquals("db-01", allList.get(0).get("node"));
        assertEquals(false, allList.get(0).get("up"));
        assertEquals("web-01", allList.get(1).get("node"));
    }

    @Test
    void clustersEmptyReturnsEmptyArray() {
        K8sController c = new K8sController(new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        }), service, null, null, audit);
        ResponseEntity<?> res = c.clusters(principal("u", true, "container:read"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) body(res).get("clusters");
        assertTrue(list.isEmpty());
    }

    @Test
    void liveConfigsAreSortedNames() {
        ResponseEntity<?> res = controller(service).liveConfigs();
        assertEquals(200, res.getStatusCode().value());
        assertEquals(List.of("alpha", "zeta"), body(res).get("clusters"));
    }

    @Test
    void liveEndpointsReturn501WhenDisabled() {
        K8sController c = controller(null);
        ResponseEntity<?> configs = c.liveConfigs();
        assertEquals(200, configs.getStatusCode().value());
        assertEquals(List.of(), body(configs).get("clusters"));

        ResponseEntity<?> query = c.live("alpha", "pods", "", "", "", "", null, null);
        assertEquals(501, query.getStatusCode().value());
        assertTrue(String.valueOf(query.getBody()).contains("k8s-live.yaml"));

        ResponseEntity<?> write = c.restart("alpha", "default", "Deployment", "web", null,
                principal("u", true, "container:write"), request("POST", "/x"));
        assertEquals(501, write.getStatusCode().value());
        assertTrue(String.valueOf(body(write).get("error")).contains("k8s-live.yaml"));
    }

    @Test
    void liveQueryValidatesCapabilityAndParams() {
        K8sController c = controller(service);
        AuthPrincipal p = principal("u", true, "container:read");
        assertEquals(400, c.live("alpha", "secrets", "", "", "", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "pods", "../x", "", "", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "events", "default", "a/b", "", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "object", "default", "web", "secret", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "object", "", "web", "pods", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "logs", "", "web-1", "", "", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "logs", "default", "web-1", "", "Bad_Name", null, null).getStatusCode().value());
        assertEquals(400, c.live("alpha", "logs", "default", "web-1", "", "", "abc", null).getStatusCode().value());
        ResponseEntity<?> range = c.live("alpha", "logs", "default", "web-1", "", "", "0", null);
        assertEquals(400, range.getStatusCode().value());
        assertTrue(String.valueOf(range.getBody()).contains("超出允许范围（1 ~ 500）"));
        assertTrue(requests.isEmpty(), "参数不合法时不得请求 apiserver");
    }

    @Test
    void liveQueryProxiesToApiServerAndMapsErrors() {
        K8sController c = controller(service);
        ResponseEntity<?> ok = c.live("alpha", "pods", "default", "", "", "", null, null);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals("container.pods", body(ok).get("kind"));
        assertEquals("GET /api/v1/namespaces/default/pods?limit=500", requests.get(0));

        ResponseEntity<?> missing = c.live("no-such", "pods", "", "", "", "", null, null);
        assertEquals(502, missing.getStatusCode().value());
        assertEquals("no-such", body(missing).get("cluster"));
        assertEquals(false, body(missing).get("live"));
        assertTrue(String.valueOf(body(missing).get("error")).contains("未在"));

        apiserverStatus = 403;
        apiserverBody = "{\"message\":\"forbidden\"}";
        ResponseEntity<?> upstream = c.live("alpha", "pods", "", "", "", "", null, null);
        assertEquals(502, upstream.getStatusCode().value());
        assertTrue(String.valueOf(body(upstream).get("error")).contains("403"));
    }

    @Test
    void writeValidatesParamsBeforeCallingApiServer() {
        K8sController c = controller(service);
        AuthPrincipal p = principal("u", true, "container:write");
        assertEquals(400, c.restart("alpha", "../x", "Deployment", "web", null, p, request("POST", "/x")).getStatusCode().value());
        assertEquals(400, c.restart("alpha", "default", "Job", "web", null, p, request("POST", "/x")).getStatusCode().value());
        assertEquals(400, c.restart("alpha", "", "Deployment", "web", null, p, request("POST", "/x")).getStatusCode().value());
        assertEquals(400, c.scale("alpha", "default", "Deployment", "web", "9999", null, p, request("POST", "/x")).getStatusCode().value());
        assertEquals(400, c.deletePod("alpha", "default", "a/b", null, p, request("DELETE", "/x")).getStatusCode().value());
        assertTrue(requests.isEmpty());
    }

    @Test
    void writeHitsApiServerAndRecordsAudit() {
        K8sController c = controller(service);
        AuthPrincipal p = principal("ops1", true, "container:write");
        ResponseEntity<?> res = c.restart("alpha", "default", "Deployment", "web", "发布",
                p, request("POST", "/api/v1/container/k8s/live/alpha/restart"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals("container.restart", body(res).get("kind"));
        assertEquals(List.of("PATCH /apis/apps/v1/namespaces/default/deployments/web"), requests);
        List<AuditEvent> events = audit.list(10, "", "container");
        assertEquals(1, events.size());
        assertEquals("ops1", events.get(0).user);
        assertEquals("container.restart", events.get(0).action);
        assertEquals("重启工作负载 Deployment/web @alpha", events.get(0).detail);
        assertTrue(events.get(0).succeeded);
        assertEquals(200, events.get(0).status);
    }

    @Test
    void writeFailureStillAuditedAs502() {
        apiserverStatus = 500;
        apiserverBody = "{\"message\":\"boom\"}";
        K8sController c = controller(service);
        ResponseEntity<?> res = c.deletePod("alpha", "default", "web-1", null,
                principal("ops1", true, "container:write"),
                request("DELETE", "/api/v1/container/k8s/live/alpha/pod"));
        assertEquals(502, res.getStatusCode().value());
        assertEquals(false, body(res).get("live"));
        List<AuditEvent> events = audit.list(10, "", "container");
        assertEquals(1, events.size());
        assertEquals("container.delete", events.get(0).action);
        assertEquals(502, events.get(0).status);
        assertFalse(events.get(0).succeeded);
    }

    @Test
    void permissionAnnotationsAreDeclared() throws Exception {
        assertPerm("clusters", "container:read");
        assertPerm("liveConfigs", "container:read");
        assertPerm("live", "container:read");
        assertPerm("restart", "container:write");
        assertPerm("scale", "container:write");
        assertPerm("deletePod", "container:write");
    }

    private void assertPerm(String method, String expected) throws Exception {
        List<Method> matches = new ArrayList<>();
        for (Method m : K8sController.class.getMethods()) {
            if (m.getName().equals(method)) {
                matches.add(m);
            }
        }
        assertFalse(matches.isEmpty(), "缺少方法 " + method);
        RequirePermission rp = matches.get(0).getAnnotation(RequirePermission.class);
        assertNotNull(rp, method + " 缺少权限注解");
        assertEquals(expected, rp.value());
    }
}
