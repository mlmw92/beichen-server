package com.inspur.beichen.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class MetricCatalogControllerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private MetricsCatalogController controller;

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        when(vm.queryInstant(any(), any(), any())).thenReturn(List.of());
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
        register("h1", "g1");
        register("h2", "g2");
        controller = new MetricsCatalogController(vm, nodes);
    }

    @Test
    void catalogCoversGoRegistry() {
        assertEquals(288, MetricCatalog.all().size());
    }

    @Test
    void groupsMetricsByCategoryAndSortsCategories() {
        ResponseEntity<?> response = controller.catalog();

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();

        @SuppressWarnings("unchecked")
        Map<String, List<MetricMeta>> catalog = (Map<String, List<MetricMeta>>) body.get("catalog");
        assertEquals("CPU 使用率", catalog.get("cpu").get(0).title());

        @SuppressWarnings("unchecked")
        List<String> categories = (List<String>) body.get("categories");
        List<String> sorted = new ArrayList<>(categories);
        sorted.sort(String::compareTo);
        assertEquals(sorted, categories);
        assertTrue(categories.contains("cpu"));
        assertTrue(categories.contains("log"));
        assertTrue(categories.contains("probe"));
        assertFalse(categories.contains("host"), "Go 版 host 分类刻意留空，不在目录中");
    }

    @Test
    void alertGroupsCarryChineseTitlesAndPutNonAlertMetricsLast() {
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) controller.catalog().getBody();
        @SuppressWarnings("unchecked")
        List<MetricCatalog.CategoryView> groups = (List<MetricCatalog.CategoryView>) body.get("alertGroups");

        MetricCatalog.CategoryView memory = groups.stream()
                .filter(g -> g.key().equals("memory")).findFirst().orElseThrow();
        assertEquals("内存", memory.title());
        List<String> names = memory.metrics().stream().map(MetricMeta::name).toList();
        assertTrue(names.indexOf("mem_total_bytes") > names.indexOf("mem_available_bytes"),
                "不可告警的容量指标应排在组内最后");
    }

    @Test
    void jsonOmitsEmptyOptionalFields() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.valueToTree(MetricCatalog.find("cpu_usage"));
        assertFalse(node.has("noAlert"));
        assertFalse(node.has("dynamic"));
        assertEquals("high", node.get("worseWhen").asText());

        JsonNode cores = mapper.valueToTree(MetricCatalog.find("cpu_cores"));
        assertTrue(cores.get("noAlert").asBoolean());
        assertFalse(cores.has("worseWhen"));
    }

    @Test
    void activeMarksOnlyMetricsWithSeries() {
        when(vm.queryInstant(null, "cpu_usage", Map.of()))
                .thenReturn(List.of(new Series(Map.of("node", "h1"), List.of(new Point(1, 1)))));

        ResponseEntity<?> response = controller.active("cpu", null, null);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items =
                (List<Map<String, Object>>) ((Map<String, Object>) response.getBody()).get("items");
        assertEquals(2, items.size());
        assertEquals("cpu_usage", items.get(0).get("name"));
        assertEquals(true, items.get(0).get("active"));
        assertEquals("cpu_cores", items.get(1).get("name"));
        assertEquals(false, items.get(1).get("active"));
    }

    @Test
    void activeSkipsStorageForRestrictedUserWithoutVisibleNodes() {
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("no-such-group")), 0);

        ResponseEntity<?> response = controller.active("cpu", null, p);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items =
                (List<Map<String, Object>>) ((Map<String, Object>) response.getBody()).get("items");
        assertTrue(items.stream().noneMatch(i -> (Boolean) i.get("active")));
        verify(vm, never()).queryInstant(any(), any(), any());
    }

    @Test
    void activeRejectsForeignNode() {
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);

        ResponseEntity<?> response = controller.active("cpu", "h2", p);

        assertEquals(403, response.getStatusCode().value());
        verify(vm, never()).queryInstant(any(), any(), any());
    }

    @Test
    void activeFiltersSeriesByVisibleNode() {
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);
        when(vm.queryInstant(eq(null), eq("cpu_usage"), any()))
                .thenReturn(List.of(new Series(Map.of("node", "h2"), List.of(new Point(1, 1)))));
        when(vm.queryInstant(eq(null), eq("cpu_cores"), any()))
                .thenReturn(List.of(new Series(Map.of("node", "h1"), List.of(new Point(1, 1)))));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>)
                ((Map<String, Object>) controller.active("cpu", null, p).getBody()).get("items");

        assertEquals(false, items.get(0).get("active"), "h2 不在范围内");
        assertEquals(true, items.get(1).get("active"));
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
