package com.inspur.beichen.container;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** Docker 管理面：端点清单、直连查询投影、参数校验、写操作与审计。 */
class DockerControllerTest {

    private NodeRegistry nodes;
    private DockerService service;
    private AuditStore audit;
    private DockerController controller;
    private HttpServer daemon;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile String daemonBody = "{}";
    private volatile int daemonStatus = 200;

    @BeforeEach
    void setUp() throws Exception {
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        daemon = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        daemon.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] out = daemonBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(daemonStatus, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
            exchange.close();
        });
        daemon.start();
        register("web-01", "g1", "local-docker", "tcp://127.0.0.1:" + daemon.getAddress().getPort(), true);
        register("db-01", "g2", "db-docker", "unix:///var/run/docker.sock", false);
        service = new DockerService(nodes);
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        controller = new DockerController(nodes, service, null, audit);
    }

    @AfterEach
    void tearDown() {
        daemon.stop(0);
    }

    private void register(String host, String group, String epName, String addr, boolean reachable) {
        ReportPayload p = new ReportPayload();
        p.node = host;
        p.group = group;
        p.ip = "10.0.0.1";
        ReportPayload.DockerEndpoint ep = new ReportPayload.DockerEndpoint();
        ep.node = host;
        ep.name = epName;
        ep.addr = addr;
        ep.reachable = reachable;
        p.dockerEndpoints = List.of(ep);
        nodes.register(p);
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

    private static byte[] frames(String... lines) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String line : lines) {
            byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
            out.write(1);
            out.write(0);
            out.write(0);
            out.write(0);
            out.write((data.length >> 24) & 0xff);
            out.write((data.length >> 16) & 0xff);
            out.write((data.length >> 8) & 0xff);
            out.write(data.length & 0xff);
            out.writeBytes(data);
        }
        return out.toByteArray();
    }

    @Test
    void endpointsAreScopedSortedAndNeverExposeAddress() {
        ResponseEntity<?> res = controller.endpoints(principal("u", false, "docker:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<DockerService.EndpointView> list = (List<DockerService.EndpointView>) body(res).get("endpoints");
        assertEquals(1, list.size());
        assertEquals("web-01", list.get(0).node());
        assertFalse(list.get(0).unixSocket());
        assertTrue(list.get(0).reachable());

        ResponseEntity<?> all = controller.endpoints(principal("u", true, "docker:read"));
        @SuppressWarnings("unchecked")
        List<DockerService.EndpointView> allList = (List<DockerService.EndpointView>) body(all).get("endpoints");
        assertEquals(2, allList.size());
        assertEquals("db-01", allList.get(0).node());
        assertTrue(allList.get(0).unixSocket());

        String raw = String.valueOf(all.getBody());
        assertFalse(raw.contains("docker.sock"));
        assertFalse(raw.contains("127.0.0.1"));
        assertFalse(raw.contains("addr"));
    }

    @Test
    void containersQueryHitsDaemonAndProjectsRows() {
        daemonBody = """
                [{"Id":"aaaaaaaaaaaa1111222233334444","Names":["/web-1"],"Image":"nginx:1.27",
                  "State":"running","Status":"Up 2 hours","Created":1700000000,
                  "Ports":[{"IP":"0.0.0.0","PrivatePort":80,"PublicPort":8080,"Type":"tcp"}]}]
                """;
        ResponseEntity<?> res = controller.containers("web-01", "local-docker", null,
                principal("u", true, "docker:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> b = body(res);
        assertEquals("docker.containers", b.get("kind"));
        assertEquals("local-docker", b.get("cluster"));
        assertEquals(1, b.get("total"));
        assertTrue(requests.get(0).contains("GET /containers/json?all=true"));
        @SuppressWarnings("unchecked")
        List<List<String>> rows = (List<List<String>>) b.get("rows");
        assertEquals("web-1", rows.get(0).get(0));
        assertEquals("Up 2 hours", rows.get(0).get(1));
        assertEquals("nginx:1.27", rows.get(0).get(2));
        assertTrue(rows.get(0).get(3).contains("8080"));
        assertEquals("aaaaaaaaaaaa", rows.get(0).get(5));
    }

    @Test
    void endpointValidationAndScopeErrors() {
        assertEquals(400, controller.containers("", "local-docker", null,
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(400, controller.containers("web-01", "", null,
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(404, controller.containers("db-01", "db-docker", null,
                principal("u", false, "docker:read")).getStatusCode().value());
        assertEquals(404, controller.containers("ghost", "x", null,
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(400, controller.containers("web-01", "local-docker", "maybe",
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(400, controller.inspect("../bad", "web-01", "local-docker",
                principal("u", true, "docker:read")).getStatusCode().value());
    }

    @Test
    void unreachableUnixSocketExplainsWithoutAddress() {
        ResponseEntity<?> res = controller.containers("db-01", "db-docker", null,
                principal("u", true, "docker:read"));
        assertEquals(502, res.getStatusCode().value());
        String raw = String.valueOf(res.getBody());
        assertTrue(raw.contains("unix socket"));
        assertTrue(raw.contains("tcp://"));
        assertFalse(raw.contains("/var/run/docker.sock"));
        assertEquals(false, body(res).get("live"));
    }

    @Test
    void inspectProjectsWhitelistAndHidesSecrets() {
        daemonBody = """
                {"Id":"bbbbbbbbbbbb1111222233334444","Name":"/app","Created":"2024-01-01T00:00:00Z",
                 "Image":"sha256:img","State":{"Status":"running","Running":true,"Pid":42,"ExitCode":0,
                   "StartedAt":"2024-01-01T00:00:00Z","RestartCount":2,
                   "Health":{"Status":"unhealthy","FailingStreak":3}},
                 "Config":{"Image":"app:1","Hostname":"host1","User":"1000","WorkingDir":"/app",
                   "Env":["DB_PASSWORD=super-secret","APP_ENV=prod"],
                   "Labels":{"com.docker.compose.project":"demo","secret-key":"top-secret"},
                   "Entrypoint":["/bin/app"],"Cmd":["--serve"]},
                 "HostConfig":{"NetworkMode":"bridge","Privileged":true,
                   "RestartPolicy":{"Name":"on-failure","MaximumRetryCount":5}},
                 "Mounts":[{"Type":"bind","Source":"/data","Destination":"/app/data","Mode":"rw","RW":true}],
                 "NetworkSettings":{"Ports":{"80/tcp":[{"HostIp":"0.0.0.0","HostPort":"8080"}]},
                   "Networks":{"bridge":{"IPAddress":"172.17.0.2","MacAddress":"aa:bb"}}}}
                """;
        ResponseEntity<?> res = controller.inspect("app", "web-01", "local-docker",
                principal("u", true, "docker:read"));
        assertEquals(200, res.getStatusCode().value());
        String raw = String.valueOf(res.getBody());
        assertFalse(raw.contains("super-secret"));
        assertFalse(raw.contains("top-secret"));
        assertTrue(raw.contains("DB_PASSWORD"));
        assertTrue(raw.contains("com.docker.compose.project=demo"));
        assertTrue(raw.contains("不健康") || raw.contains("unhealthy"));
        assertTrue(raw.contains("是"));
        assertTrue(raw.contains("5"));
        assertTrue(requests.get(0).endsWith("/containers/app/json"));
    }

    @Test
    void logsDemuxFramesAndValidateRange() {
        daemonBody = "binary-placeholder";
        // 用自定义字节响应替换（含多路复用帧头）
        daemon.removeContext("/");
        daemon.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] out = frames("line-one", "line-two");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
            exchange.close();
        });
        ResponseEntity<?> res = controller.logs("app", "web-01", "local-docker", null, null,
                principal("u", true, "docker:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<List<String>> rows = (List<List<String>>) body(res).get("rows");
        assertEquals(2, rows.size());
        assertEquals("line-one", rows.get(0).get(0));
        assertEquals("line-two", rows.get(1).get(0));
        assertTrue(requests.get(0).contains("tail=200"));

        assertEquals(400, controller.logs("app", "web-01", "local-docker", "501", null,
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(400, controller.logs("app", "web-01", "local-docker", "abc", null,
                principal("u", true, "docker:read")).getStatusCode().value());
        assertEquals(400, controller.logs("app", "web-01", "local-docker", null, "86401",
                principal("u", true, "docker:read")).getStatusCode().value());
    }

    @Test
    void imagesListReportsDangling() {
        daemonBody = """
                [{"Id":"cccccccccccc1111222233334444","RepoTags":null,"RepoDigests":[],"Created":1700000000,"Size":2048},
                 {"Id":"dddddddddddd1111222233334444","RepoTags":["nginx:1.27"],"Created":1700000000,"Size":1048576}]
                """;
        ResponseEntity<?> res = controller.images("web-01", "local-docker",
                principal("u", true, "docker:read"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<List<String>> rows = (List<List<String>>) body(res).get("rows");
        assertEquals("<none>:<none>", rows.get(0).get(0));
        assertEquals("2.00 KiB", rows.get(0).get(2));
        assertEquals("nginx:1.27", rows.get(1).get(0));
        assertTrue(String.valueOf(body(res).get("notice")).contains("悬空"));
    }

    @Test
    void lifecycleWriteHitsDaemonAndWritesAudit() {
        daemonStatus = 204;
        daemonBody = "";
        ResponseEntity<?> res = controller.stop("web-1", "web-01", "local-docker", "20", "排障",
                principal("ops1", true, "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/stop"));
        assertEquals(200, res.getStatusCode().value());
        assertEquals("docker.stop", body(res).get("kind"));
        assertTrue(requests.get(0).contains("POST /containers/web-1/stop?t=20"));
        List<com.inspur.beichen.audit.AuditEvent> events = audit.list(10, "", "docker");
        assertEquals(1, events.size());
        assertEquals("stop", events.get(0).action);
        assertEquals("ops1", events.get(0).user);
        assertTrue(events.get(0).detail.contains("停止容器 web-1"));
        assertTrue(events.get(0).detail.contains("web-01"));
        assertTrue(events.get(0).succeeded);

        // start 不接受 timeout；stop 默认宽限期 10 秒
        controller.start("web-1", "web-01", "local-docker", null,
                principal("ops1", true, "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/start"));
        assertTrue(requests.get(1).contains("POST /containers/web-1/start"));
        assertEquals(400, controller.start("web-1", "web-01", "local-docker", "5",
                principal("ops1", true, "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/start")).getStatusCode().value());
        controller.stop("web-1", "web-01", "local-docker", null, null,
                principal("ops1", true, "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/stop"));
        assertTrue(requests.get(2).contains("?t=10"));
        // 删除容器不带 v=1
        controller.remove("web-1", "web-01", "local-docker", "true", null,
                principal("ops1", true, "docker:write"),
                request("DELETE", "/api/v1/container/docker/containers/web-1"));
        String del = requests.get(requests.size() - 1);
        assertTrue(del.contains("DELETE /containers/web-1?force=true"));
        assertFalse(del.contains("v=1"));
    }

    @Test
    void writeNotModifiedIsTranslatedAndFailureStillAudited() {
        daemonStatus = 304;
        daemonBody = "";
        ResponseEntity<?> res = controller.start("web-1", "web-01", "local-docker", null,
                principal("ops1", true, "docker:write"),
                request("POST", "/api/v1/container/docker/containers/web-1/start"));
        assertEquals(502, res.getStatusCode().value());
        assertTrue(String.valueOf(body(res).get("error")).contains("304"));
        List<com.inspur.beichen.audit.AuditEvent> events = audit.list(10, "", "docker");
        assertEquals(1, events.size());
        assertFalse(events.get(0).succeeded);
        assertEquals(502, events.get(0).status);

        daemonStatus = 409;
        daemonBody = "{\"message\":\"container is already stopped\"}";
        ResponseEntity<?> conflict = controller.removeImage("img-1", "web-01", "local-docker", "false", null,
                principal("ops1", true, "docker:write"),
                request("DELETE", "/api/v1/container/docker/images/img-1"));
        assertEquals(502, conflict.getStatusCode().value());
        assertTrue(String.valueOf(body(conflict).get("error")).contains("container is already stopped"));
        assertTrue(requests.get(requests.size() - 1).contains("DELETE /images/img-1?force=false"));
    }

    @Test
    void permissionAnnotationsMatchRoutes() throws Exception {
        assertPerm("endpoints", "docker:read");
        assertPerm("info", "docker:read");
        assertPerm("containers", "docker:read");
        assertPerm("inspect", "docker:read");
        assertPerm("logs", "docker:read");
        assertPerm("images", "docker:read");
        assertPerm("start", "docker:write");
        assertPerm("stop", "docker:write");
        assertPerm("restart", "docker:write");
        assertPerm("remove", "docker:write");
        assertPerm("removeImage", "docker:write");
    }

    private void assertPerm(String method, String expected) throws Exception {
        List<Method> matches = new ArrayList<>();
        for (Method m : DockerController.class.getMethods()) {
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
