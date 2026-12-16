package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 指标区间/即时查询：标签过滤、节点冲突校验与受限身份序列范围过滤。 */
class MetricsQueryControllerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        register("web-01", "g1");
        register("db-01", "g2");
        mvc = MockMvcBuilders.standaloneSetup(new QueryController(vm, nodes))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private void register(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
    }

    private static AuthPrincipal limited() {
        return new AuthPrincipal("ops", "ops", List.of(), List.of("nodes:read"),
                Scope.restricted(List.of("g1")), 0);
    }

    @Test
    void forwardsLabelFiltersAndResolvesNodeFromLabels() throws Exception {
        when(vm.queryRange(eq("web-01"), eq("cpu_usage"), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of(new Series(Map.of("node", "web-01"),
                        List.of(new Point(1000L, 1.5)))));

        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("step", "5000")
                        .param("labels.node", "web-01").param("labels.job", "frontend")
                        .param("labels", "env=prod")
                        .param("instance", "i-1")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, AuthPrincipal.superAdmin("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.series[0].points[0].value").value(1.5));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(vm).queryRange(eq("web-01"), eq("cpu_usage"), labels.capture(),
                eq(1000L), eq(61000L), eq(5000L));
        assertFalse(labels.getValue().containsKey("node"));
        assertEquals("frontend", labels.getValue().get("job"));
        assertEquals("prod", labels.getValue().get("env"));
        assertEquals("i-1", labels.getValue().get("instance"));
    }

    @Test
    void rejectsConflictingNodeTargetsAndOutOfScopeNode() throws Exception {
        AuthPrincipal scoped = limited();
        for (String[] params : new String[][]{
                {"node", "web-01", "labels.node", "db-01"},
                {"node", "web-01", "labels.node", ""},
                {"node", "web-01", "node", "db-01"},
                {"labels.node", "web-01", "labels.node", "db-01"}}) {
            var req = get("/api/v1/query/range")
                    .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                    .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped);
            for (int i = 0; i < params.length; i += 2) {
                req.param(params[i], params[i + 1]);
            }
            mvc.perform(req).andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("node", "db-01")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isForbidden());
        verifyNoInteractions(vm);
    }

    @Test
    void restrictedCrossNodeQueryFiltersSeriesAndEmptyScopeSkipsStorage() throws Exception {
        when(vm.queryRange(eq(""), eq("cpu_usage"), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of(
                        new Series(Map.of("node", "db-01"), List.of(new Point(1000L, 2))),
                        new Series(Map.of("node", "web-01"), List.of(new Point(1000L, 1))),
                        new Series(Map.of("job", "unattributed"), List.of(new Point(1000L, 3))),
                        new Series(Map.of("node", "ghost"), List.of(new Point(1000L, 4)))));

        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, limited()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.series.length()").value(1))
                .andExpect(jsonPath("$.series[0].labels.node").value("web-01"));

        reset(vm);
        AuthPrincipal emptyGroup = new AuthPrincipal("dev", "dev", List.of(),
                List.of("nodes:read"), Scope.restricted(List.of()), 0);
        mvc.perform(get("/api/v1/query/range")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, emptyGroup))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.series.length()").value(0));
        verifyNoInteractions(vm);
    }

    @Test
    void latestSupportsLabelFiltersAndScopedSeriesFiltering() throws Exception {
        when(vm.queryInstant(eq("web-01"), eq("cpu_usage"), anyMap()))
                .thenReturn(List.of(new Series(Map.of("node", "web-01", "job", "frontend"),
                        List.of(new Point(1000L, 9.5)))));

        mvc.perform(get("/api/v1/query/latest")
                        .param("metric", "cpu_usage")
                        .param("labels.node", "web-01").param("labels.job", "frontend")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, limited()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.point.value").value(9.5))
                .andExpect(jsonPath("$.series.length()").value(1));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(vm).queryInstant(eq("web-01"), eq("cpu_usage"), labels.capture());
        assertEquals("frontend", labels.getValue().get("job"));
        assertFalse(labels.getValue().containsKey("node"));

        mvc.perform(get("/api/v1/query/latest").param("metric", "cpu_usage")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, limited()))
                .andExpect(status().isBadRequest());
    }
}
