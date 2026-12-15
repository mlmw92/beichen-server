package com.inspur.beichen.ingest;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = IngestController.class)
@Import(IngestControllerTest.TestBeans.class)
class IngestControllerTest {

    @TestConfiguration
    static class TestBeans {
        @Bean
        LegacyConfig legacyConfig() {
            return new LegacyConfig(":0",
                    new LegacyConfig.Tsdb("victoriametrics", "http://127.0.0.1:1", "http://127.0.0.1:1",
                            "/api/v1/write", "/api/v1/query", "/api/v1/query_range", 1, 1),
                    new LegacyConfig.Database("mysql", "jdbc:h2:mem:ingest", 4, 2, 60, ""),
                    new LegacyConfig.Auth(false, "", "", "test-secret"),
                    new LegacyConfig.AgentAuth(true, "agent-secret"));
        }

        @Bean
        AgentAuth agentAuth(LegacyConfig cfg) {
            return new AgentAuth(cfg.agentAuth());
        }

        @Bean
        NodeStore nodeStore() {
            return new NodeStore() {
                @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
                @Override public void upsert(com.inspur.beichen.node.Node node) { }
                @Override public void flushHeartbeats(List<Heartbeat> states) { }
            };
        }

        @Bean
        NodeRegistry nodeRegistry(NodeStore store) {
            return new NodeRegistry(store);
        }

        @Bean
        MetricEnricher metricEnricher() {
            return new MetricEnricher();
        }

        @Bean
        RemoteWriteRecorder remoteWriteRecorder() {
            return new RemoteWriteRecorder();
        }
    }

    static class RemoteWriteRecorder extends RemoteWriteClient {
        final List<Metric> written = new CopyOnWriteArrayList<>();

        RemoteWriteRecorder() {
            super("http://127.0.0.1:1", "/api/v1/write", 1);
        }

        @Override
        public void write(List<Metric> metrics) {
            written.addAll(metrics);
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    RemoteWriteRecorder recorder;

    @Autowired
    NodeRegistry nodes;

    @Test
    void acceptsReportAndWritesEnrichedMetrics() throws Exception {
        mvc.perform(post("/api/v1/report")
                        .header("X-Agent-Secret", "agent-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new String(getClass().getResourceAsStream("/fixtures/report-minimal.json").readAllBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertEquals("prod", nodes.get("test-host").orElseThrow().group);
        assertEquals(1, recorder.written.size());
        assertEquals("test-host", recorder.written.get(0).node);
        assertEquals("prod", recorder.written.get(0).labels.get("group"));
    }

    @Test
    void rejectsWrongAgentSecret() throws Exception {
        mvc.perform(post("/api/v1/report")
                        .header("X-Agent-Secret", "wrong")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"node\":\"h1\",\"metrics\":[]}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void reportResponseCarriesUpgradeCommandUntilAgentShaMatches() throws Exception {
        nodes.requestUpgrade("up-host", "target-sha", "v2");
        String oldReport = "{\"node\":\"up-host\",\"arch\":\"amd64\",\"version\":\"v1\","
                + "\"binSHA256\":\"old-sha\",\"metrics\":[]}";
        mvc.perform(post("/api/v1/report")
                        .header("X-Agent-Secret", "agent-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oldReport))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.command").value("upgrade"));

        String newReport = "{\"node\":\"up-host\",\"arch\":\"amd64\",\"version\":\"v2\","
                + "\"binSHA256\":\"target-sha\",\"metrics\":[]}";
        mvc.perform(post("/api/v1/report")
                        .header("X-Agent-Secret", "agent-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(newReport))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.command").doesNotExist());
    }
}
