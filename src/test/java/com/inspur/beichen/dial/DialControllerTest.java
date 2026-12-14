package com.inspur.beichen.dial;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 拨测接口：任务 CRUD 与 latest 聚合（含 24h 可用率/延迟曲线、内存异常原因）。 */
class DialControllerTest {

    private DialTaskStore store;
    private final AtomicLong now = new AtomicLong(1_700_000_900_000L);
    private StubVm vm;

    @BeforeEach
    void setUp() {
        store = new DialTaskStore(new ConfigDocumentStore(TestDb.newJdbc()));
        vm = new StubVm();
    }

    private DialController controller() {
        return new DialController(store, vm, now::get);
    }

    private static DialTask task(String id, String name, String type, String target) {
        return new DialTask(id, name, type, target, 0, 0, 0, true, false,
                "warning", List.of(), 0, 0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> response) {
        return (Map<String, Object>) response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> byName(Map<String, Object> body) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object o : (List<Object>) body.get("results")) {
            Map<String, Object> r = (Map<String, Object>) o;
            out.put((String) r.get("name"), r);
        }
        return out;
    }

    @Test
    void crudListCreateUpdateDelete() {
        DialController c = controller();

        ResponseEntity<?> created = c.create(task("", "站点A", "http", "127.0.0.1"));
        assertEquals(200, created.getStatusCode().value());
        DialTask saved = (DialTask) created.getBody();
        assertTrue(saved.id().startsWith("dt-"));
        assertEquals(60, saved.interval(), "创建时归一化默认值");
        assertEquals(10, saved.timeout());

        @SuppressWarnings("unchecked")
        Map<String, Object> listed = body(c.list());
        assertEquals(1, ((List<?>) listed.get("tasks")).size());

        ResponseEntity<?> updated = c.update(saved.id(),
                new DialTask("ignored", "改名", "tcp", "127.0.0.1:80", 30, 5, 2,
                        false, true, "critical", List.of("email"), 0, 0));
        assertEquals(200, updated.getStatusCode().value());
        DialTask after = (DialTask) updated.getBody();
        assertEquals(saved.id(), after.id(), "路径 ID 覆盖请求体");
        assertEquals("改名", after.name());
        assertEquals(2, after.failThreshold());

        ResponseEntity<?> missingUpdate = c.update("dt-none", task("", "x", "http", "a"));
        assertEquals(404, missingUpdate.getStatusCode().value());
        assertEquals("task not found", body(missingUpdate).get("error"));

        ResponseEntity<?> deleted = c.delete(saved.id());
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(Boolean.TRUE, body(deleted).get("ok"));
        assertEquals(404, c.delete(saved.id()).getStatusCode().value());
    }

    @Test
    void latestAggregatesInstant24hHistoryAndErrors() {
        DialTask a = store.create(task("", "站点A", "http", "127.0.0.1"));
        DialTask b = store.create(task("", "站点B", "tcp", "127.0.0.1:80"));
        store.recordResult(new DialResult(b.id(), false, 15.0, 0, 0, 0, "连接拒绝"));

        vm.instant.put("dial_test_up", List.of(
                series("站点A", "http", "127.0.0.1", 1_700_000_000_000L, 1),
                series("站点B", "tcp", "127.0.0.1:80", 1_700_000_100_000L, 0)));
        vm.instant.put("dial_test_latency", List.of(
                series("站点A", "http", "127.0.0.1", 1_700_000_000_000L, 12.345),
                series("站点B", "tcp", "127.0.0.1:80", 1_700_000_100_000L, 15.0)));
        vm.instant.put("dial_test_cert_expiry", List.of(
                series("站点A", "http", "127.0.0.1", 1_700_000_000_000L, 5.678)));
        vm.range.put("dial_test_latency", List.of(new Series(
                Map.of("name", "站点A"),
                List.of(new Point(1_700_000_000_000L, 10.5), new Point(1_700_000_300_000L, 15.5)))));
        vm.range.put("dial_test_up", List.of(
                new Series(Map.of("name", "站点A"), List.of(
                        new Point(1_700_000_000_000L, 1),
                        new Point(1_700_000_300_000L, 1),
                        new Point(1_700_000_600_000L, 0))),
                new Series(Map.of("name", "站点B"), List.of(
                        new Point(1_700_000_100_000L, 0)))));

        ResponseEntity<?> response = controller().latest();

        assertEquals(200, response.getStatusCode().value());
        Map<String, Map<String, Object>> results = byName(body(response));
        assertEquals(2, results.size());
        Map<String, Object> ra = results.get("站点A");
        assertEquals("http", ra.get("type"));
        assertEquals("127.0.0.1", ra.get("target"));
        assertEquals(Boolean.TRUE, ra.get("up"));
        assertEquals(12.35, ra.get("latency"));
        assertEquals(5.68, ra.get("certExpiry"));
        assertEquals(1_700_000_000_000L, ra.get("checkedAt"));
        assertEquals(66.67, ra.get("uptime"));
        assertNull(ra.get("error"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) ra.get("latencyHistory");
        assertEquals(2, history.size());
        assertEquals(10.5, history.get(0).get("value"));

        Map<String, Object> rb = results.get("站点B");
        assertEquals(Boolean.FALSE, rb.get("up"));
        assertEquals("连接拒绝", rb.get("error"));
        assertEquals(0.0, rb.get("uptime"));
        assertFalse(rb.containsKey("certExpiry"), "certExpiry 为 0 时省略");
        assertFalse(rb.containsKey("latencyHistory"), "无历史曲线时省略");

        assertEquals(List.of("dial_test_up", "dial_test_latency", "dial_test_cert_expiry"),
                vm.instantMetrics);
        assertEquals(List.of("dial_test_latency", "dial_test_up"), vm.rangeMetrics);
        assertEquals(now.get() - 86_400_000L, vm.rangeStart);
        assertEquals(now.get(), vm.rangeEnd);
        assertEquals(300_000L, vm.rangeStep);
    }

    @Test
    void latestReturnsEmptyWhenUpInstantQueryFails() {
        vm.failMetric = "dial_test_up";

        ResponseEntity<?> response = controller().latest();

        assertEquals(200, response.getStatusCode().value());
        assertTrue(((List<?>) body(response).get("results")).isEmpty());
    }

    @Test
    void latestWithoutHistoryUsesMinusOneUptimeAndOmitsOptionalFields() {
        DialTask a = store.create(task("", "新站点", "http", "127.0.0.1"));
        vm.instant.put("dial_test_up", List.of(
                series("新站点", "http", "127.0.0.1", 1_700_000_000_000L, 1)));
        vm.instant.put("dial_test_latency", List.of(
                series("新站点", "http", "127.0.0.1", 1_700_000_000_000L, 8.0)));

        Map<String, Object> r = byName(body(controller().latest())).get("新站点");

        assertEquals(-1.0, r.get("uptime"));
        assertFalse(r.containsKey("certExpiry"));
        assertFalse(r.containsKey("error"));
        assertFalse(r.containsKey("latencyHistory"));
        assertEquals(8.0, r.get("latency"));
    }

    @Test
    void permissionsAreSeparatedReadAndWrite() throws Exception {
        assertPermission("list", "probe:read");
        assertPermission("latest", "probe:read");
        assertPermission("create", "probe:write");
        assertPermission("update", "probe:write");
        assertPermission("delete", "probe:write");
    }

    private static void assertPermission(String method, String expected) throws Exception {
        Method m = null;
        for (Method candidate : DialController.class.getMethods()) {
            if (candidate.getName().equals(method)) {
                m = candidate;
                break;
            }
        }
        assertNotNull(m, "缺少方法 " + method);
        RequirePermission rp = m.getAnnotation(RequirePermission.class);
        assertNotNull(rp, method + " 缺少权限注解");
        assertEquals(expected, rp.value());
    }

    private static Series series(String name, String type, String target, long ts, double value) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("name", name);
        labels.put("type", type);
        labels.put("target", target);
        return new Series(labels, List.of(new Point(ts, value)));
    }

    private static final class StubVm extends VmQueryClient {
        final Map<String, List<Series>> instant = new LinkedHashMap<>();
        final Map<String, List<Series>> range = new LinkedHashMap<>();
        final List<String> instantMetrics = new ArrayList<>();
        final List<String> rangeMetrics = new ArrayList<>();
        String failMetric = "";
        long rangeStart;
        long rangeEnd;
        long rangeStep;

        StubVm() {
            super("http://127.0.0.1:1", "/query", "/query_range", 1);
        }

        @Override
        public List<Series> queryInstant(String node, String metric, Map<String, String> labels) {
            instantMetrics.add(metric);
            if (metric.equals(failMetric)) {
                throw new RuntimeException("时序库不可用");
            }
            return instant.getOrDefault(metric, List.of());
        }

        @Override
        public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                       long startMs, long endMs, long stepMs) {
            rangeMetrics.add(metric);
            rangeStart = startMs;
            rangeEnd = endMs;
            rangeStep = stepMs;
            return range.getOrDefault(metric, List.of());
        }
    }
}
