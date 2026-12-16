package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 指标 CSV 导出：参数校验、表头选择、范围过滤、标签解析与公式注入消毒。 */
class MetricsExportControllerTest {

    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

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
        MetricsExportController controller = new MetricsExportController(vm, nodes);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private void register(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
    }

    private static AuthPrincipal limited(String... permissions) {
        return new AuthPrincipal("ops", "ops", List.of(), List.of(permissions),
                Scope.restricted(List.of("g1")), 0);
    }

    private static String csvTime(long ms) {
        return CSV_TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault()));
    }

    @Test
    void validatesRequiredParamsAndRange() throws Exception {
        AuthPrincipal admin = AuthPrincipal.superAdmin("admin");
        mvc.perform(get("/api/v1/metrics/export").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/metrics/export").param("metric", "cpu usage")
                        .param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/metrics/export").param("metric", "cpu_usage")
                        .param("start", "1000").param("end", "1000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/metrics/export").param("metric", "cpu_usage")
                        .param("start", "1000").param("end", String.valueOf(1000 + 7L * 24 * 3600 * 1000 + 1))
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(vm);
    }

    @Test
    void singleSeriesExportsSimpleCsvWithBomAndDefaultStep() throws Exception {
        when(vm.queryRange(eq("web-01"), eq("cpu_usage"), anyMap(), eq(1000L), eq(61000L), eq(1000L)))
                .thenReturn(List.of(new Series(Map.of("node", "web-01"),
                        List.of(new Point(1000L, 12.5), new Point(2000L, 2)))));

        MvcResult res = mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("node", "web-01")
                        .param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, AuthPrincipal.superAdmin("admin")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=metric_cpu_usage_1000_61000.csv"))
                .andReturn();
        byte[] body = res.getResponse().getContentAsByteArray();
        assertEquals((byte) 0xEF, body[0]);
        assertEquals((byte) 0xBB, body[1]);
        assertEquals((byte) 0xBF, body[2]);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        String[] lines = text.split("\n");
        assertEquals(3, lines.length);
        assertEquals("timestamp,value", lines[0]);
        assertEquals(csvTime(1000L) + ",12.5", lines[1]);
        assertEquals(csvTime(2000L) + ",2", lines[2]);
    }

    @Test
    void multiSeriesExportsLabelsColumnSortedAndEscaped() throws Exception {
        when(vm.queryRange(any(), eq("cpu_usage"), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of(
                        new Series(Map.of("__name__", "cpu_usage", "node", "web,01", "job", "app\"server"),
                                List.of(new Point(1000L, 2))),
                        new Series(Map.of("node", "db-01"),
                                List.of(new Point(2000L, 3)))));

        MvcResult res = mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("step", "5000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, AuthPrincipal.superAdmin("admin")))
                .andExpect(status().isOk())
                .andReturn();
        String text = new String(res.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8)
                .replace("﻿", "");
        String[] lines = text.split("\n");
        assertEquals("timestamp,labels,value", lines[0]);
        assertEquals(csvTime(1000L) + ",\"job=app\"\"server node=web,01\",2", lines[1]);
        assertEquals(csvTime(2000L) + ",node=db-01,3", lines[2]);
        verify(vm).queryRange(eq(""), eq("cpu_usage"), anyMap(), eq(1000L), eq(61000L), eq(5000L));
    }

    @Test
    void sanitizesFormulaCells() throws Exception {
        when(vm.queryRange(any(), anyString(), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of(
                        new Series(Map.of("node", "web-01"), List.of(new Point(1000L, 1))),
                        new Series(Map.of("node", "=cmd|' /C calc'!A0"), List.of(new Point(2000L, 2)))));

        MvcResult res = mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, AuthPrincipal.superAdmin("admin")))
                .andExpect(status().isOk())
                .andReturn();
        String text = new String(res.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        // 标签串以 node= 开头，不触发公式前缀；若标签键本身以 = 开头则应前置单引号
        assertTrue(text.contains("node==cmd|' /C calc'!A0"));
    }

    @Test
    void restrictedUserOnlySeesOwnedSeriesAndEmptyScopeSkipsStorage() throws Exception {
        when(vm.queryRange(any(), eq("cpu_usage"), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of(
                        new Series(Map.of("node", "db-01", "job", "database"), List.of(new Point(1000L, 2))),
                        new Series(Map.of("node", "web-01", "job", "frontend"), List.of(new Point(1000L, 1))),
                        new Series(Map.of("job", "unattributed"), List.of(new Point(1000L, 3))),
                        new Series(Map.of("node", "ghost"), List.of(new Point(1000L, 4)))));

        AuthPrincipal scoped = limited("metrics:export");
        MvcResult res = mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isOk())
                .andReturn();
        String text = new String(res.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8)
                .replace("﻿", "");
        assertFalse(text.contains("db-01"));
        assertFalse(text.contains("ghost"));
        String[] lines = text.split("\n");
        assertEquals("timestamp,value", lines[0]);
        assertEquals(2, lines.length);
        assertEquals(csvTime(1000L) + ",1", lines[1]);
        verify(vm, times(1)).queryRange(eq(""), eq("cpu_usage"), anyMap(), eq(1000L), eq(61000L), eq(1000L));

        reset(vm);
        AuthPrincipal emptyGroup = new AuthPrincipal("dev", "dev", List.of(),
                List.of("metrics:export"), Scope.restricted(List.of()), 0);
        MvcResult headerOnly = mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, emptyGroup))
                .andExpect(status().isOk())
                .andReturn();
        String only = new String(headerOnly.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8)
                .replace("﻿", "");
        assertEquals("timestamp,value\n", only);
        verifyNoInteractions(vm);
    }

    @Test
    void rejectsConflictingOrOutOfScopeTargetsBeforeQuery() throws Exception {
        AuthPrincipal scoped = limited("metrics:export");
        mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("node", "web-01").param("labels", "node=db-01")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("node", "web-01").param("labels.node", "")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("labels", "node=db-01")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("node", "ghost")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, scoped))
                .andExpect(status().isForbidden());
        verifyNoInteractions(vm);
    }

    @Test
    void parsesInstanceAndLabelFiltersAndRemovesNodeFromMatchers() throws Exception {
        when(vm.queryRange(eq("web-01"), eq("cpu_usage"), anyMap(), anyLong(), anyLong(), anyLong()))
                .thenReturn(List.of());

        mvc.perform(get("/api/v1/metrics/export")
                        .param("metric", "cpu_usage").param("start", "1000").param("end", "61000")
                        .param("instance", "i-1").param("labels", "job=frontend,env=prod")
                        .param("labels.node", "web-01").param("labels.disk", "sda")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, AuthPrincipal.superAdmin("admin")))
                .andExpect(status().isOk());

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Map<String, String>> labelsCaptor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(vm).queryRange(eq("web-01"), eq("cpu_usage"), labelsCaptor.capture(),
                eq(1000L), eq(61000L), eq(1000L));
        Map<String, String> labels = labelsCaptor.getValue();
        assertFalse(labels.containsKey("node"), "node 不应作为重复标签传给时序库");
        assertEquals("i-1", labels.get("instance"));
        assertEquals("frontend", labels.get("job"));
        assertEquals("prod", labels.get("env"));
        assertEquals("sda", labels.get("disk"));
    }

    @Test
    void requiresMetricsExportPermission() throws Exception {
        Method m = MetricsExportController.class.getMethod("export",
                org.springframework.util.MultiValueMap.class, AuthPrincipal.class);
        RequirePermission rp = m.getAnnotation(RequirePermission.class);
        assertNotNull(rp);
        assertEquals("metrics:export", rp.value());
    }
}
