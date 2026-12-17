package com.inspur.beichen.log;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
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
    private AssetStore assets;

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
        assets = new AssetStore(TestDb.newJdbc());
        controller = new LogQueryController(logs, nodes, assets);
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

    @Test
    void attachesLogSourceAndPodAssetMaps() {
        assets.createManual(AssetStore.TYPE_HOST, "web-01", "web-01", "h1",
                Map.of("logSource", "applog"), "tester", "req-1");
        assets.upsertDiscovered(AssetStore.TYPE_POD, "k8s/c1/demo/web-1", "web-1", "h2",
                Map.of("namespace", "demo"));

        LogHit h1 = new LogHit();
        h1.node = "h1";
        h1.source = "applog";
        LogHit h2 = new LogHit();
        h2.node = "h2";
        h2.source = "podlog";
        h2.origin = new LogHit.LogOriginView();
        h2.origin.namespace = "demo";
        h2.origin.pod = "web-1";
        LogHit.Result res = new LogHit.Result();
        res.lines = List.of(h1, h2);
        when(logs.query(any(LogQuery.class), anyInt())).thenReturn(res);

        ResponseEntity<?> response = controller.query(1000L, 2000L, null, null,
                null, null, null, null, 200, null, null);

        assertEquals(200, response.getStatusCode().value());
        LogHit.Result body = (LogHit.Result) response.getBody();
        assertNotNull(body.assets);
        LogHit.AssetRef host = body.assets.get("applog|h1").get(0);
        assertEquals("web-01", host.naturalKey);
        assertEquals("主机", host.typeTitle);
        assertNotNull(body.podAssets);
        LogHit.AssetRef pod = body.podAssets.get("demo|web-1").get(0);
        assertEquals("web-1", pod.name);
        assertEquals("容器（Pod）", pod.typeTitle);
    }

    @Test
    void assetMapHonorsGroupAndLabelScope() {
        Asset visible = assets.createManual(AssetStore.TYPE_HOST, "h1-a", "h1-a", "h1",
                Map.of("logSource", "applog"), "tester", "req-1");
        assets.setLabels(visible.id, Map.of("biz", "a"), List.of(), "tester", "req-1");
        Asset wrongLabel = assets.createManual(AssetStore.TYPE_HOST, "h1-b", "h1-b", "h1",
                Map.of("logSource", "applog"), "tester", "req-2");
        assets.setLabels(wrongLabel.id, Map.of("biz", "b"), List.of(), "tester", "req-2");
        assets.createManual(AssetStore.TYPE_HOST, "h2-a", "h2-a", "h2",
                Map.of("logSource", "applog"), "tester", "req-3");

        LogHit hit = new LogHit();
        hit.node = "h1";
        hit.source = "applog";
        LogHit.Result res = new LogHit.Result();
        res.lines = List.of(hit);
        when(logs.query(any(LogQuery.class), anyInt())).thenReturn(res);

        Scope scope = Scope.restricted(List.of("g1"));
        scope.assetMode = Scope.ASSET_LIMITED;
        scope.assetLabels = List.of(new Scope.AssetScope("biz", "a"));
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(), scope, 0);

        ResponseEntity<?> response = controller.query(1000L, 2000L, null, null,
                null, null, null, null, 200, null, p);

        LogHit.Result body = (LogHit.Result) response.getBody();
        List<LogHit.AssetRef> refs = body.assets.get("applog|h1");
        assertNotNull(refs);
        assertEquals(1, refs.size());
        assertEquals("h1-a", refs.get(0).naturalKey);
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
