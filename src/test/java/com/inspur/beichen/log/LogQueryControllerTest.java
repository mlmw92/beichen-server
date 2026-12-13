package com.inspur.beichen.log;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class LogQueryControllerTest {

    private VictoriaLogsClient logs;
    private LogQueryController controller;
    private NodeRegistry nodes;

    @BeforeEach
    void setUp() {
        logs = mock(VictoriaLogsClient.class);
        when(logs.enabled()).thenReturn(true);
        when(logs.query(any(LogQuery.class), anyInt())).thenReturn(new LogHit.Result());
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
        register("h1", "g1");
        register("h2", "g2");
        controller = new LogQueryController(logs, nodes);
    }

    @Test
    void bindsNodesSourcesFieldsAndPods() {
        ResponseEntity<?> response = controller.query(1000L, 2000L, "err", null,
                "h1,h2", "syslog", List.of("status:500"), List.of("ns|pod1"), 200, null, null);

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<LogQuery> captor = ArgumentCaptor.forClass(LogQuery.class);
        verify(logs).query(captor.capture(), eq(0));
        LogQuery q = captor.getValue();
        assertEquals(List.of("h1", "h2"), q.nodes);
        assertEquals(List.of("syslog"), q.sources);
        assertEquals("500", q.fields.get("status"));
        assertEquals("ns", q.pods.get(0).namespace());
        assertEquals("pod1", q.pods.get(0).pod());
        assertEquals(200, q.limit);
    }

    @Test
    void restrictedUserOnlySeesOwnNodes() {
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                com.inspur.beichen.auth.Scope.restricted(List.of("g1")), 0);

        controller.query(null, null, null, null, null, null, null, null, 200, null, p);

        ArgumentCaptor<LogQuery> captor = ArgumentCaptor.forClass(LogQuery.class);
        verify(logs).query(captor.capture(), eq(0));
        assertEquals(List.of("h1"), captor.getValue().nodes);
    }

    @Test
    void restrictedUserWithNoMatchingNodeGetsEmptyResult() {
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                com.inspur.beichen.auth.Scope.restricted(List.of("no-such-group")), 0);

        ResponseEntity<?> response = controller.query(null, null, null, null,
                "h1,h2", null, null, null, 200, null, p);

        assertEquals(200, response.getStatusCode().value());
        verify(logs, never()).query(any(), anyInt());
    }

    @Test
    void rejectsBadCursor() {
        ResponseEntity<?> response = controller.query(null, null, null, null,
                null, null, null, null, 200, "not-a-cursor", null);

        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    void backendResponseUsesGoShapeAndReportsProbeFailure() {
        Map<String, Object> info = new VictoriaLogsClient(
                new LegacyConfig.LogVictoriaLogs("http://127.0.0.1:1", 1, 1, 4096, 1024)).backendInfo();

        assertEquals("victorialogs", info.get("backend"));
        @SuppressWarnings("unchecked")
        Map<String, Object> capabilities = (Map<String, Object>) info.get("capabilities");
        assertEquals(Boolean.TRUE, capabilities.get("fullTextIndex"));
        assertFalse(((List<?>) capabilities.get("notes")).isEmpty());
        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) info.get("storage");
        assertTrue(((String) storage.get("probeError")).startsWith("探测外部后端失败"));
    }

    @Test
    void fieldsGroupsNamesBySource() {
        when(logs.sources()).thenReturn(List.of("applog", "nginx_access"));
        when(logs.fieldNames("applog")).thenReturn(List.of("level", "status"));
        when(logs.fieldNames("nginx_access")).thenReturn(List.of("remote_addr"));

        ResponseEntity<?> response = controller.fields(null);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, List<String>> fields =
                (Map<String, List<String>>) ((Map<String, Object>) response.getBody()).get("fields");
        assertEquals(List.of("level", "status"), fields.get("applog"));
        assertEquals(List.of("remote_addr"), fields.get("nginx_access"));
    }

    @Test
    void fieldsHonorsSourcesParamAndSkipsInvalidNames() {
        when(logs.fieldNames("applog")).thenReturn(List.of("level"));

        ResponseEntity<?> response = controller.fields("applog,AppLog");

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, List<String>> fields =
                (Map<String, List<String>>) ((Map<String, Object>) response.getBody()).get("fields");
        assertEquals(List.of("applog"), new ArrayList<>(fields.keySet()));
        verify(logs, never()).fieldNames("AppLog");
    }

    @Test
    void fieldsReturns503WhenDisabled() {
        when(logs.enabled()).thenReturn(false);

        ResponseEntity<?> response = controller.fields(null);

        assertEquals(503, response.getStatusCode().value());
    }

    @Test
    void ruleTemplateBuildsGoCompatibleRule() {
        ResponseEntity<?> response = controller.ruleTemplate("applog", "err", null);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> rule = (Map<String, Object>) response.getBody();
        assertEquals("日志 err（applog）", rule.get("name"));
        assertEquals("applog_log_err_total", rule.get("metric"));
        assertEquals(">", rule.get("operator"));
        assertEquals(0, rule.get("threshold"));
        assertEquals("5m", rule.get("for"));
        assertEquals("warning", rule.get("severity"));
        assertEquals("all", rule.get("scope"));
        assertNull(rule.get("nodes"));
        assertEquals(true, rule.get("enabled"));
        assertNotNull(rule.get("desc"));
    }

    @Test
    void ruleTemplateNarrowsScopeToNode() {
        ResponseEntity<?> response = controller.ruleTemplate("applog", "err", " web-01 ");

        @SuppressWarnings("unchecked")
        Map<String, Object> rule = (Map<String, Object>) response.getBody();
        assertEquals("specified", rule.get("scope"));
        assertEquals(List.of("web-01"), rule.get("nodes"));
    }

    @Test
    void ruleTemplateRejectsInvalidNames() {
        assertEquals(400, controller.ruleTemplate("AppLog", "err", null).getStatusCode().value());
        assertEquals(400, controller.ruleTemplate("applog", "err-1", null).getStatusCode().value());
        assertEquals(400, controller.ruleTemplate(null, "err", null).getStatusCode().value());
        assertEquals(400, controller.ruleTemplate("applog", null, null).getStatusCode().value());
    }

    @Test
    void backendReturns503WhenDisabled() {
        when(logs.enabled()).thenReturn(false);

        ResponseEntity<?> response = controller.backend();

        assertEquals(503, response.getStatusCode().value());
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
