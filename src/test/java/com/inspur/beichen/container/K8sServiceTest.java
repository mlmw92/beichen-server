package com.inspur.beichen.container;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** K8s 直连查询投影与写操作请求形状。 */
class K8sServiceTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> accepts = new CopyOnWriteArrayList<>();
    private final List<String> contentTypes = new CopyOnWriteArrayList<>();
    private final List<String> auths = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private volatile String responseBody = "{}";
    private volatile Function<String, String> router;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            requests.add(exchange.getRequestMethod() + " " + path + (query == null ? "" : "?" + query));
            accepts.add(String.valueOf(exchange.getRequestHeaders().getFirst("Accept")));
            contentTypes.add(String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")));
            auths.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String body = responseBody;
            if (router != null) {
                String routed = router.apply(path);
                if (routed != null) {
                    body = routed;
                }
            }
            int code = status.get();
            if (router != null && path.endsWith("/jobs")) {
                code = 403;
                body = "{\"message\":\"forbidden\"}";
            }
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private K8sLiveConfig config() throws Exception {
        Path file = tmp.resolve("k8s-live.yaml");
        Files.writeString(file, "clusters:\n  - name: k3s-dev\n    apiServer: \"http://127.0.0.1:"
                + server.getAddress().getPort() + "\"\n    token: tk\n");
        return new K8sLiveConfig(file);
    }

    @Test
    void logsAcceptIsWildcardAndRowsArePlainText() throws Exception {
        responseBody = "line-1\nline-2\n";
        ContainerQueryResult res = new K8sService(config())
                .queryLogs("k3s-dev", "default", "web-1", "app", 200, 3600);

        assertFalse(accepts.get(0).contains("text/plain"), "apiserver 的 /log 送 text/plain 会 406");
        assertEquals("*/*", accepts.get(0));
        assertEquals("GET /api/v1/namespaces/default/pods/web-1/log", requests.get(0).split("\\?")[0]);
        for (String want : List.of("tailLines=200", "sinceSeconds=3600", "container=app")) {
            assertTrue(requests.get(0).contains(want), "查询参数缺 " + want + ": " + requests.get(0));
        }
        assertEquals(2, res.rows.size());
        assertEquals(List.of("line-1"), res.rows.get(0));
        assertEquals("container.logs", res.kind);
    }

    @Test
    void logsTruncateLongLinesAndMarkNotice() throws Exception {
        responseBody = "a".repeat(600) + "\n\nshort\n";
        ContainerQueryResult res = new K8sService(config())
                .queryLogs("k3s-dev", "default", "web-1", "", 200, 0);

        assertEquals(2, res.rows.size());
        assertEquals(501, res.rows.get(0).get(0).length());
        assertTrue(res.rows.get(0).get(0).endsWith("…"));
        assertTrue(res.notice.contains("Pod default/web-1 · 第一个容器 · 最近 200 行"));
        assertTrue(res.notice.contains("1 行因过长被截断"));
    }

    @Test
    void podsShowChineseEffectiveStatus() throws Exception {
        responseBody = """
                {"items":[
                  {"metadata":{"namespace":"default","name":"web-1"},
                   "spec":{"nodeName":"node-1"},
                   "status":{"phase":"Running","podIP":"10.1.2.3","containerStatuses":[
                     {"name":"app","ready":true,"restartCount":6,"state":{}}]}},
                  {"metadata":{"namespace":"default","name":"crash-demo"},
                   "spec":{"nodeName":"node-1"},
                   "status":{"phase":"Running","containerStatuses":[
                     {"name":"app","state":{"waiting":{"reason":"CrashLoopBackOff"}}}]}}
                ]}""";
        ContainerQueryResult res = new K8sService(config())
                .queryPods("k3s-dev", "default");

        assertTrue(requests.get(0).startsWith("GET /api/v1/namespaces/default/pods?limit=500"));
        assertEquals(2, res.rows.size());
        assertEquals("运行中", res.rows.get(0).get(2));
        assertEquals("1/1", res.rows.get(0).get(3));
        assertEquals("6", res.rows.get(0).get(4));
        assertEquals("崩溃重启中", res.rows.get(1).get(2));
        assertEquals("—", res.rows.get(1).get(6));
    }

    @Test
    void workloadsProjectionAndPartialFailureNotice() throws Exception {
        router = path -> {
            if (path.endsWith("/deployments")) {
                return """
                        {"items":[{"metadata":{"namespace":"default","name":"web"},
                          "spec":{"replicas":2},"status":{"readyReplicas":1,"availableReplicas":1}}]}""";
            }
            if (path.endsWith("/daemonsets")) {
                return """
                        {"items":[{"metadata":{"namespace":"default","name":"agent"},
                          "status":{"desiredNumberScheduled":3,"numberReady":3,"numberScheduled":3}}]}""";
            }
            return "{\"items\":[]}";
        };
        ContainerQueryResult res = new K8sService(config())
                .queryWorkloads("k3s-dev", "");

        assertEquals(2, res.rows.size());
        assertEquals("Deployment", res.rows.get(0).get(0));
        assertEquals("2", res.rows.get(0).get(3));
        assertEquals("1", res.rows.get(0).get(4));
        assertEquals("副本不足", res.rows.get(0).get(6));
        assertEquals("DaemonSet", res.rows.get(1).get(0));
        assertEquals("就绪", res.rows.get(1).get(6));
        assertTrue(res.notice.contains("Job 读取失败：apiserver 返回 403"));
    }

    @Test
    void eventsSortByTimeDescAndFilterByObject() throws Exception {
        responseBody = """
                {"items":[
                  {"metadata":{"namespace":"default"},"type":"Normal","reason":"Started","count":1,
                   "lastTimestamp":"2026-10-02T08:00:00Z","involvedObject":{"kind":"Pod","name":"web-1"}},
                  {"metadata":{"namespace":"default"},"type":"Warning","reason":"BackOff","count":4,
                   "lastTimestamp":"2026-10-02T09:00:00Z","involvedObject":{"kind":"Pod","name":"web-1"}}
                ]}""";
        ContainerQueryResult res = new K8sService(config())
                .queryEvents("k3s-dev", "default", "web-1");

        assertTrue(requests.get(0).contains("fieldSelector=involvedObject.name%3Dweb-1"));
        assertEquals(2, res.rows.size());
        assertEquals("2026-10-02 09:00:00", res.rows.get(0).get(0));
        assertEquals("BackOff", res.rows.get(0).get(3));
        assertEquals("2026-10-02 08:00:00", res.rows.get(1).get(0));
    }

    @Test
    void objectProjectionHidesEnvValuesAndConfigMapData() throws Exception {
        responseBody = """
                {"metadata":{"namespace":"default","creationTimestamp":"2026-10-02T08:30:00Z",
                  "labels":{"app":"web","tier":"front"}},
                 "spec":{"nodeName":"node-1","containers":[{"name":"app","image":"nginx:1.25",
                   "env":[{"name":"DB_PASS","value":"secret-value"},{"name":"MODE","value":"prod"}]}]},
                 "status":{"phase":"Running","podIP":"10.1.2.3","qosClass":"Burstable",
                   "containerStatuses":[{"name":"app","ready":true,"restartCount":2,"state":{}}],
                   "conditions":[{"type":"Ready","status":"True","message":"ok"}]}}""";
        ContainerQueryResult pod = new K8sService(config())
                .queryObject("k3s-dev", "default", "pods", "web-1");
        assertTrue(pod.rows.stream().anyMatch(r -> r.equals(List.of("状态", "运行中"))));
        assertTrue(pod.rows.stream().anyMatch(r -> r.equals(List.of("容器环境变量名", "app: DB_PASS, MODE"))));
        assertTrue(pod.rows.stream().anyMatch(r -> r.equals(List.of("容器状态", "app: Running（重启 2 次）"))));
        assertTrue(pod.rows.stream().noneMatch(r -> r.get(1).contains("secret-value")));
        assertTrue(pod.notice.contains("环境变量只返回变量名"));

        responseBody = """
                {"metadata":{"namespace":"default"},
                 "data":{"password":"p@ss","app.yaml":"x"},"binaryData":{"blob":"eA=="}}""";
        ContainerQueryResult cm = new K8sService(config())
                .queryObject("k3s-dev", "default", "configmaps", "app");
        assertTrue(cm.rows.stream().anyMatch(r -> r.equals(List.of("配置键", "password"))));
        assertTrue(cm.rows.stream().anyMatch(r -> r.equals(List.of("配置键", "app.yaml"))));
        assertTrue(cm.rows.stream().anyMatch(r -> r.equals(List.of("二进制键", "blob"))));
        assertTrue(cm.rows.stream().noneMatch(r -> r.get(1).contains("p@ss")));
        assertTrue(cm.notice.contains("ConfigMap 只返回键名"));
    }

    @Test
    void restartPatchesTemplateAnnotation() throws Exception {
        ContainerQueryResult res = new K8sService(config())
                .restartWorkload("k3s-dev", "default", "Deployment", "web");

        assertEquals("PATCH /apis/apps/v1/namespaces/default/deployments/web", requests.get(0));
        assertEquals("application/merge-patch+json", contentTypes.get(0));
        assertTrue(bodies.get(0).contains("kubectl.kubernetes.io/restartedAt"));
        assertEquals("container.restart", res.kind);
        assertEquals(List.of("已重启 Deployment/web（滚动重启，服务不中断）"), res.rows.get(0));
    }

    @Test
    void scalePatchesScaleSubresource() throws Exception {
        ContainerQueryResult res = new K8sService(config())
                .scaleWorkload("k3s-dev", "default", "StatefulSet", "db", 3);

        assertEquals("PATCH /apis/apps/v1/namespaces/default/statefulsets/db/scale", requests.get(0));
        assertEquals("application/merge-patch+json", contentTypes.get(0));
        assertTrue(bodies.get(0).contains("\"replicas\":3"));
        assertEquals("container.scale", res.kind);
        assertEquals(List.of("已把 StatefulSet/db 的副本数调整为 3"), res.rows.get(0));
    }

    @Test
    void deletePodSendsDelete() throws Exception {
        responseBody = "{\"kind\":\"Status\",\"status\":\"Success\"}";
        ContainerQueryResult res = new K8sService(config())
                .deletePod("k3s-dev", "default", "web-1");

        assertEquals("DELETE /api/v1/namespaces/default/pods/web-1", requests.get(0));
        assertEquals("container.delete", res.kind);
        assertEquals(List.of("已删除 Pod web-1（控制器会重建它）"), res.rows.get(0));
    }

    @Test
    void scaleRejectsDaemonSetWithoutRequest() throws Exception {
        K8sProxyException ex = assertThrows(K8sProxyException.class,
                () -> new K8sService(config()).scaleWorkload("k3s-dev", "default", "DaemonSet", "agent", 2));
        assertTrue(ex.getMessage().contains("DaemonSet 的副本数由节点数决定"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void writeSurfacesApiServerError() throws Exception {
        status.set(403);
        responseBody = "{\"message\":\"deployments.apps \\\"web\\\" is forbidden\"}";
        K8sProxyException ex = assertThrows(K8sProxyException.class,
                () -> new K8sService(config()).restartWorkload("k3s-dev", "default", "Deployment", "web"));
        assertTrue(ex.getMessage().contains("403"));
        assertTrue(ex.getMessage().contains("forbidden"));
    }

    @Test
    void unknownClusterNamesConfigPath() throws Exception {
        K8sLiveConfig cfg = config();
        K8sProxyException ex = assertThrows(K8sProxyException.class,
                () -> new K8sService(cfg).queryPods("no-such", ""));
        assertTrue(ex.getMessage().contains("集群 \"no-such\" 未在 " + cfg.path() + " 中配置"));
    }

    @Test
    void sendsBearerToken() throws Exception {
        responseBody = "{\"items\":[]}";
        new K8sService(config()).queryPods("k3s-dev", "");
        assertEquals("GET /api/v1/pods?limit=500", requests.get(0));
        assertEquals("Bearer tk", auths.get(0));
    }
}
