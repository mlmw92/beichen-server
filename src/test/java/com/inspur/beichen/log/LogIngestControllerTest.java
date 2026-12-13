package com.inspur.beichen.log;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.ingest.AgentAuth;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LogIngestControllerTest {

    private VictoriaLogsClient logs;
    private LogRateLimiter limiter;
    private LogIngestController controller;
    private NodeRegistry nodes;

    @BeforeEach
    void setUp() {
        logs = mock(VictoriaLogsClient.class);
        when(logs.enabled()).thenReturn(true);
        LogHit.AppendResult ok = new LogHit.AppendResult();
        ok.accepted = 1;
        when(logs.append(any(LogBatch.class))).thenReturn(ok);
        limiter = mock(LogRateLimiter.class);
        when(limiter.allow(anyString(), anyLong(), anyLong())).thenReturn(true);
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<com.inspur.beichen.node.Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(com.inspur.beichen.node.Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        LegacyConfig.LogVictoriaLogs logCfg = new LegacyConfig.LogVictoriaLogs("", 10, 30, 200, 1000);
        LegacyConfig cfg = new LegacyConfig(":0", tsdb(), database(),
                new LegacyConfig.Auth(false, "", "", ""),
                new LegacyConfig.AgentAuth(false, ""), logCfg, "", "", 60);
        controller = new LogIngestController(new AgentAuth(cfg.agentAuth()), logs, nodes, limiter, cfg);
    }

    @Test
    void acceptsDeclaredSource() {
        register("h1", List.of("syslog"));

        ResponseEntity<?> response = controller.ingest(null, request("""
                {"node":"h1","source":"syslog","lines":[{"ts":1765584000000,"text":"hello"}]}
                """));

        assertEquals(200, response.getStatusCode().value());
        verify(logs).append(any(LogBatch.class));
    }

    @Test
    void rejectsUndeclaredSource() {
        register("h1", List.of("nginx"));

        ResponseEntity<?> response = controller.ingest(null, request("""
                {"node":"h1","source":"syslog","lines":[{"text":"hello"}]}
                """));

        assertEquals(403, response.getStatusCode().value());
        verify(logs, never()).append(any());
    }

    @Test
    void rejectsOversizedBody() {
        ResponseEntity<?> response = controller.ingest(null, request("x".repeat(201)));

        assertEquals(413, response.getStatusCode().value());
    }

    @Test
    void returns429WhenRateLimited() {
        when(limiter.allow(anyString(), anyLong(), anyLong())).thenReturn(false);
        register("h1", List.of());

        MockHttpServletRequest req = request("""
                {"node":"h1","source":"syslog","lines":[{"text":"hello"}]}
                """);
        ResponseEntity<?> response = controller.ingest(null, req);

        assertEquals(429, response.getStatusCode().value());
        assertEquals("1", response.getHeaders().getFirst("Retry-After"));
    }

    @Test
    void mapsBackendFailureTo502() {
        when(logs.append(any(LogBatch.class)))
                .thenThrow(new VictoriaLogsClient.BackendUnavailableException("down"));
        register("h1", List.of());

        ResponseEntity<?> response = controller.ingest(null, request("""
                {"node":"h1","source":"syslog","lines":[{"text":"hello"}]}
                """));

        assertEquals(502, response.getStatusCode().value());
    }

    @Test
    void rejectsNullLineInsteadOfCrashing() {
        register("h1", List.of());

        ResponseEntity<?> response = controller.ingest(null, request("""
                {"node":"h1","source":"syslog","lines":[null]}
                """));

        assertEquals(400, response.getStatusCode().value());
        verify(logs, never()).append(any());
    }

    @Test
    void rejectsInvalidOrigin() {
        register("h1", List.of());

        ResponseEntity<?> response = controller.ingest(null, request("""
                {"node":"h1","source":"syslog","origin":{"namespace":"BAD SPACE","pod":"p"},"lines":[{"text":"hello"}]}
                """));

        assertEquals(400, response.getStatusCode().value());
    }

    private void register(String name, List<String> sources) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.capabilities = new ReportPayload.Capabilities();
        p.capabilities.logSources = sources;
        nodes.register(p);
    }

    private static MockHttpServletRequest request(String body) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setContent(body.getBytes(StandardCharsets.UTF_8));
        return req;
    }

    private static LegacyConfig.Tsdb tsdb() {
        return new LegacyConfig.Tsdb("victoriametrics", "http://127.0.0.1:8428", "http://127.0.0.1:8428",
                "/api/v1/write", "/api/v1/query", "/api/v1/query_range", 10, 30);
    }

    private static LegacyConfig.Database database() {
        return new LegacyConfig.Database("mysql", "jdbc:h2:mem:x", 2, 1, 1800, "");
    }
}
