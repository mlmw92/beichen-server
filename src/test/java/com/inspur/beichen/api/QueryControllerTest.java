package com.inspur.beichen.api;

import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({NodeController.class, QueryController.class})
@Import(QueryControllerTest.TestBeans.class)
class QueryControllerTest {

    @TestConfiguration
    static class TestBeans {
        @Bean
        NodeRegistry nodeRegistry() {
            NodeRegistry r = new NodeRegistry(new NodeStore() {
                @Override public List<Node> loadAll() { return List.of(); }
                @Override public void upsert(Node node) { }
                @Override public void flushHeartbeats(List<Heartbeat> states) { }
            });
            com.inspur.beichen.ingest.ReportPayload p = new com.inspur.beichen.ingest.ReportPayload();
            p.node = "h1";
            p.group = "prod";
            p.mode = "collect";
            p.metrics = List.of();
            r.register(p);
            return r;
        }

        @Bean
        VmQueryClient vmQueryClient() {
            VmQueryClient c = mock(VmQueryClient.class);
            when(c.queryRange(anyString(), anyString(), anyMap(), anyLong(), anyLong(), anyLong()))
                    .thenReturn(List.of(new Series(Map.of("node", "h1"),
                            List.of(new Point(1734000000000L, 12.5)))));
            when(c.queryInstant(anyString(), anyString(), anyMap()))
                    .thenReturn(List.of(new Series(Map.of("node", "h1"),
                            List.of(new Point(1734000000000L, 12.5)))));
            return c;
        }
    }

    @Autowired
    MockMvc mvc;

    @Test
    void listsNodes() throws Exception {
        mvc.perform(get("/api/v1/nodes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes[0].hostname").value("h1"));
    }

    @Test
    void returnsRangeSeries() throws Exception {
        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage")
                        .param("node", "h1")
                        .param("start", "1734000000000")
                        .param("end", "1734000120000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.series[0].points[0].value").value(12.5));
    }

    @Test
    void rejectsInvalidRange() throws Exception {
        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage")
                        .param("start", "100")
                        .param("end", "100"))
                .andExpect(status().isBadRequest());
    }
}
