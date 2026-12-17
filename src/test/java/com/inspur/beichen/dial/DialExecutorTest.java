package com.inspur.beichen.dial;

import com.inspur.beichen.ingest.Metric;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.List;

import javax.security.auth.x500.X500Principal;

import static org.junit.jupiter.api.Assertions.*;

/** 拨测执行器：HTTP 状态语义、TCP 连通、ICMP 注入与指标产出。 */
class DialExecutorTest {

    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/missing", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/down", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static DialTask task(String type, String target) {
        return new DialTask("dt-1", "站点", type, target, 60, 2, 0, true, false,
                "warning", List.of(), 0, 0);
    }

    @Test
    void hostnameMatchesDnsIpWildcardAndCnFallback() throws Exception {
        X509Certificate cert = org.mockito.Mockito.mock(X509Certificate.class);
        org.mockito.Mockito.when(cert.getSubjectAlternativeNames()).thenReturn(List.of(
                List.of(2, "localhost"), List.of(2, "*.example.com"), List.of(7, "127.0.0.1")));

        assertTrue(DialExecutor.hostnameMatches(cert, "localhost"));
        assertTrue(DialExecutor.hostnameMatches(cert, "LOCALHOST"));
        assertTrue(DialExecutor.hostnameMatches(cert, "a.example.com"));
        assertTrue(DialExecutor.hostnameMatches(cert, "127.0.0.1"));
        assertFalse(DialExecutor.hostnameMatches(cert, "example.com"));
        assertFalse(DialExecutor.hostnameMatches(cert, "a.b.example.com"));
        assertFalse(DialExecutor.hostnameMatches(cert, "127.0.0.2"));
        assertFalse(DialExecutor.hostnameMatches(cert, "other.test.com"));

        X509Certificate legacy = org.mockito.Mockito.mock(X509Certificate.class);
        org.mockito.Mockito.when(legacy.getSubjectAlternativeNames()).thenReturn(null);
        org.mockito.Mockito.when(legacy.getSubjectX500Principal())
                .thenReturn(new X500Principal("CN=legacy.example.com,O=Test"));
        assertTrue(DialExecutor.hostnameMatches(legacy, "legacy.example.com"));
        assertFalse(DialExecutor.hostnameMatches(legacy, "other.example.com"));
    }

    @Test
    void http2xxIsUpWithStatusCodeAndLatency() {
        DialExecutor executor = new DialExecutor();

        DialResult r = executor.run(task("http", "127.0.0.1:" + port + "/ok"));

        assertTrue(r.up());
        assertEquals(200, r.statusCode());
        assertTrue(r.latency() >= 0);
        assertEquals("", r.error());
        assertEquals("dt-1", r.taskId());
    }

    @Test
    void httpNon2xxUsesStatusTextAsError() {
        DialExecutor executor = new DialExecutor();

        DialResult missing = executor.run(task("http", "127.0.0.1:" + port + "/missing"));
        DialResult down = executor.run(task("http", "127.0.0.1:" + port + "/down"));

        assertFalse(missing.up());
        assertEquals(404, missing.statusCode());
        assertEquals("Not Found", missing.error());
        assertFalse(down.up());
        assertEquals("Service Unavailable", down.error());
    }

    @Test
    void httpConnectionRefusedReportsError() throws IOException {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        DialExecutor executor = new DialExecutor();

        DialResult r = executor.run(task("http", "127.0.0.1:" + unusedPort + "/ok"));

        assertFalse(r.up());
        assertFalse(r.error().isEmpty());
    }

    @Test
    void unknownTypeReportsNonEmptyError() {
        DialExecutor executor = new DialExecutor();

        DialResult r = executor.run(task("udp", "127.0.0.1:53"));

        assertFalse(r.up());
        assertFalse(r.error().isEmpty(), "未知类型也必须给出失败原因，避免前端显示「未知错误」");
        assertTrue(r.error().contains("udp"), r.error());
    }

    @Test
    void tcpReachableAndRefused() throws IOException {
        DialExecutor executor = new DialExecutor();
        try (ServerSocket socket = new ServerSocket(0)) {
            DialTask t = task("tcp", "127.0.0.1:" + socket.getLocalPort());

            DialResult ok = executor.run(t);

            assertTrue(ok.up());
            assertTrue(ok.latency() >= 0);
            assertEquals("", ok.error());
        }
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        DialResult failed = executor.run(task("tcp", "127.0.0.1:" + closedPort));

        assertFalse(failed.up());
        assertFalse(failed.error().isEmpty());
    }

    @Test
    void icmpUsesInjectedProbeAndReportsPermissionFailure() {
        DialExecutor ok = new DialExecutor((host, timeoutMs) -> 12);
        DialResult up = ok.run(task("icmp", "127.0.0.1"));
        assertTrue(up.up());
        assertEquals(12.0, up.latency());

        DialExecutor denied = new DialExecutor((host, timeoutMs) -> {
            throw new IllegalStateException("ICMP 探测不可执行: operation not permitted");
        });
        DialResult fail = denied.run(task("icmp", "127.0.0.1"));
        assertFalse(fail.up());
        assertTrue(fail.error().contains("ICMP 探测不可执行"), fail.error());
    }

    @Test
    void resultToMetricsProducesUpLatencyAndHttpsCertExpiry() {
        DialTask https = task("https", "example.com");
        DialResult r = new DialResult("dt-1", true, 23.456, 12.345, 1_800_000_000_000L, 200, "");

        List<Metric> metrics = DialExecutor.resultToMetrics(r, https, 1_000L);

        assertEquals(3, metrics.size());
        Metric up = metrics.get(0);
        assertEquals("dial_test_up", up.name);
        assertEquals(1.0, up.value);
        assertEquals(1_000L, up.timestamp);
        assertEquals("站点", up.labels.get("name"));
        assertEquals("https", up.labels.get("type"));
        assertEquals("example.com", up.labels.get("target"));
        assertEquals("dial_test_latency", metrics.get(1).name);
        assertEquals(23.46, metrics.get(1).value, 0.001);
        assertEquals("dial_test_cert_expiry", metrics.get(2).name);
        assertEquals(12.35, metrics.get(2).value, 0.001);

        DialTask http = task("http", "example.com");
        DialResult noCert = new DialResult("dt-1", false, 5.0, 0, 0, 500, "Internal Server Error");
        List<Metric> two = DialExecutor.resultToMetrics(noCert, http, 2_000L);
        assertEquals(2, two.size());
        assertEquals(0.0, two.get(0).value);
    }
}
