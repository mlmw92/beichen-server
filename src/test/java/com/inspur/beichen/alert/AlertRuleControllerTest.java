package com.inspur.beichen.alert;

import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 告警规则接口契约：路径、权限、状态码与响应形状与 Go 版一致。
 */
class AlertRuleControllerTest {

    private final RuleStoreTest.FakeStore rulesDoc = new RuleStoreTest.FakeStore();
    private final RuleStoreTest.FakeStore seedDoc = new RuleStoreTest.FakeStore();
    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private final FakeVm vm = new FakeVm();
    private RuleStore store;
    private AlertRuleController controller;

    @BeforeEach
    void setUp() {
        store = new RuleStore(
                new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml"),
                clock::get);
        controller = new AlertRuleController(store, vm);
    }

    private static AlertRule.Builder valid(String name) {
        return AlertRule.builder().name(name).severity("warning").metric("cpu_usage")
                .operator(">").threshold(90).forDuration("5m").scope("all").enabled(true);
    }

    @Test
    void listReturnsRules() {
        Map<String, Object> body = controller.list();

        @SuppressWarnings("unchecked")
        List<AlertRule> rules = (List<AlertRule>) body.get("rules");
        assertEquals(20, rules.size());
    }

    @Test
    void templatesReturnAllSixtyFiveGrouped() {
        Map<String, Object> body = controller.templates();

        @SuppressWarnings("unchecked")
        List<AlertRule> templates = (List<AlertRule>) body.get("templates");
        assertEquals(65, templates.size());
        assertEquals("主机", templates.get(0).templateGroup());
        assertTrue(templates.stream().allMatch(t -> t.id().isEmpty() && t.createdAt() == 0),
                "模板本身不是规则，不能带 ID/时间戳");
    }

    @Test
    void createValidatesBody() {
        ResponseEntity<?> bad = controller.create(AlertRule.builder().name("").severity("warning").build());
        assertEquals(400, bad.getStatusCode().value());

        ResponseEntity<?> missing = controller.create(null);
        assertEquals(400, missing.getStatusCode().value());
    }

    @Test
    void createReturnsCreatedRule() {
        ResponseEntity<?> response = controller.create(valid("新规则").build());

        assertEquals(200, response.getStatusCode().value());
        AlertRule created = (AlertRule) response.getBody();
        assertNotNull(created);
        assertTrue(created.id().startsWith("r-"));
        assertEquals("新规则", created.name());
    }

    @Test
    void updateReturnsOkOrNotFound() {
        clock.incrementAndGet();
        AlertRule created = store.create(valid("原名").build());

        ResponseEntity<?> ok = controller.update(created.id(), valid("改名").build());
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(Map.of("status", "ok"), ok.getBody());
        assertEquals("改名", store.get(created.id()).orElseThrow().name());

        ResponseEntity<?> missing = controller.update("r-nope", valid("x").build());
        assertEquals(404, missing.getStatusCode().value());
    }

    @Test
    void updateRejectsInvalidRule() {
        clock.incrementAndGet();
        AlertRule created = store.create(valid("原名").build());

        ResponseEntity<?> bad = controller.update(created.id(), AlertRule.builder().name("x").severity("fatal").build());
        assertEquals(400, bad.getStatusCode().value());
    }

    @Test
    void toggleFlipsEnabled() {
        clock.incrementAndGet();
        AlertRule created = store.create(valid("开关").enabled(true).build());

        ResponseEntity<?> response = controller.toggle(created.id());

        assertEquals(200, response.getStatusCode().value());
        assertFalse(((AlertRule) response.getBody()).enabled());
        assertFalse(store.get(created.id()).orElseThrow().enabled());

        assertEquals(404, controller.toggle("r-nope").getStatusCode().value());
    }

    @Test
    void toggleSilenceSetsAndClearsUntil() {
        clock.incrementAndGet();
        AlertRule created = store.create(valid("静默").build());

        ResponseEntity<?> on = controller.toggleSilence(created.id(), Map.of("silenced", true, "silenceUntil", 123456L));
        assertEquals(200, on.getStatusCode().value());
        AlertRule silenced = (AlertRule) on.getBody();
        assertTrue(silenced.silenced());
        assertEquals(123456L, silenced.silenceUntil());

        ResponseEntity<?> off = controller.toggleSilence(created.id(), Map.of("silenced", false));
        AlertRule resumed = (AlertRule) off.getBody();
        assertFalse(resumed.silenced());
        assertNull(resumed.silenceUntil(), "取消静默时清空截止时间");
    }

    @Test
    void deleteRemovesRule() {
        clock.incrementAndGet();
        AlertRule created = store.create(valid("删除").build());

        ResponseEntity<?> response = controller.delete(created.id());
        assertEquals(200, response.getStatusCode().value());
        assertTrue(store.get(created.id()).isEmpty());
        assertEquals(404, controller.delete(created.id()).getStatusCode().value());
    }

    @Test
    void importMergesAndExportReturnsEnvelope() {
        AlertRule imported = valid("导入规则").id("r-imported").build();
        AlertRuleController.ImportRequest body = new AlertRuleController.ImportRequest(List.of(imported), false);

        ResponseEntity<?> response = controller.importRules(body);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) response.getBody();
        assertEquals(1, result.get("created"));
        assertEquals(0, result.get("updated"));

        ResponseEntity<byte[]> export = controller.export();
        assertEquals(200, export.getStatusCode().value());
        assertTrue(export.getHeaders().getFirst("Content-Disposition").contains("alert-rules-"));
        String json = new String(export.getBody());
        assertTrue(json.contains("\"kind\": \"yingzhao-alert-rules\""));
        assertTrue(json.contains("r-imported"));
    }

    @Test
    void importRejectsEmptyBodyAndInvalidRules() {
        assertEquals(400, controller.importRules(null).getStatusCode().value());

        AlertRuleController.ImportRequest body = new AlertRuleController.ImportRequest(
                List.of(AlertRule.builder().name("").severity("warning").build()), false);
        assertEquals(400, controller.importRules(body).getStatusCode().value());
    }

    @Test
    void promqlRuleMustBeExecutable() {
        AlertRule bad = AlertRule.builder().name("表达式").type("promql").expr("bad(")
                .severity("warning").scope("all").enabled(true).build();
        ResponseEntity<?> rejected = controller.create(bad);
        assertEquals(400, rejected.getStatusCode().value());

        AlertRule good = AlertRule.builder().name("表达式").type("promql").expr("up == 0")
                .severity("warning").scope("all").enabled(true).build();
        assertEquals(200, controller.create(good).getStatusCode().value());
    }

    @Test
    void promqlPreviewMapsSeriesAndTruncates() {
        assertEquals(400, controller.preview(Map.of("expr", " ")).getStatusCode().value());
        assertEquals(400, controller.preview(Map.of("expr", "bad(")).getStatusCode().value());

        ResponseEntity<?> response = controller.preview(Map.of("expr", "up == 0"));
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(25, body.get("count"));
        assertEquals(true, body.get("truncated"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) body.get("series");
        assertEquals(20, series.size());
        assertEquals(7.0, series.get(0).get("value"));
    }

    /** 用真实 VmQueryClient 的子类模拟时序库：坏表达式抛错，正常表达式返回 25 条序列。 */
    static class FakeVm extends VmQueryClient {
        FakeVm() {
            super("http://localhost:1", "/api/v1/query", "/api/v1/query_range", 1);
        }

        @Override
        public List<Series> queryExpr(String expr) {
            if (expr.contains("bad")) {
                throw new RuntimeException("表达式解析失败: " + expr);
            }
            List<Series> out = new ArrayList<>();
            for (int i = 0; i < 25; i++) {
                out.add(new Series(Map.of("instance", "i" + i),
                        List.of(new Point(1000, i), new Point(2000, 7))));
            }
            return out;
        }
    }
}
