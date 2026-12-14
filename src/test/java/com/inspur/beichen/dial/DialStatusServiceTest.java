package com.inspur.beichen.dial;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 对外状态页：只展示公开且启用的任务，且不泄露 target/节点/错误原文。 */
class DialStatusServiceTest {

    private DialTaskStore store;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private StubVm vm;

    @BeforeEach
    void setUp() {
        store = new DialTaskStore(new ConfigDocumentStore(TestDb.newJdbc()));
        vm = new StubVm();
    }

    private DialStatusService service() {
        return new DialStatusService(store, vm, now::get);
    }

    private static DialTask task(String name, String type, String target, boolean enabled, boolean pub) {
        return new DialTask("dt-" + name, name, type, target, 60, 10, 3, enabled, pub,
                "warning", List.of(), 0, 0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("items");
    }

    @Test
    void onlyPublicAndEnabledTasksAreExposed() {
        store.create(task("官网首页", "https", "internal-web.corp:8443", true, true));
        store.create(task("内部后台", "http", "internal-admin.corp:8080", true, false));
        store.create(task("已停用服务", "tcp", "internal-old.corp:3306", false, true));
        vm.instant.put("dial_test_up", List.of(
                series("官网首页", 1, 1_700_000_000_000L),
                series("内部后台", 1, 1_700_000_000_000L),
                series("已停用服务", 1, 1_700_000_000_000L)));

        Map<String, Object> body = service().status();

        List<Map<String, Object>> list = items(body);
        assertEquals(1, list.size());
        assertEquals("官网首页", list.get(0).get("name"));
        assertEquals("up", list.get(0).get("status"));
        assertEquals("up", body.get("overall"));
        assertEquals(now.get(), body.get("updatedAt"));
    }

    @Test
    void responseLeaksNoInternals() {
        store.create(task("官网首页", "https", "internal-web.corp:8443", true, true));
        vm.instant.put("dial_test_up", List.of(series("官网首页", 0, 1_700_000_000_000L)));
        vm.instant.put("dial_test_latency", List.of(series("官网首页", 12.3, 1_700_000_000_000L)));

        Map<String, Object> body = service().status();

        String text = body.toString();
        for (String leak : List.of("internal-web.corp", "8443", "target", "node", "error")) {
            assertFalse(text.contains(leak), "对外响应不应包含 " + leak + ": " + text);
        }
        Map<String, Object> item = items(body).get(0);
        assertEquals("down", item.get("status"));
        assertEquals(12.3, item.get("latencyMs"));
        assertEquals(1_700_000_000_000L, item.get("lastCheckAt"));
        assertEquals("down", body.get("overall"));
    }

    @Test
    void overallAndUptimeWithWorstSeries() {
        store.create(task("官网首页", "https", "a", true, true));
        store.create(task("内部后台", "http", "b", true, true));
        vm.instant.put("dial_test_up", List.of(
                series("官网首页", 1, 1_700_000_000_000L),
                series("内部后台", 1, 1_700_000_000_000L)));
        vm.rangeHandler = (metric, labels) -> {
            if (!"dial_test_up".equals(metric) || !"官网首页".equals(labels.get("name"))) {
                return List.of();
            }
            return List.of(
                    new Series(Map.of("name", "官网首页"), List.of(
                            new Point(1_700_000_000_000L, 1),
                            new Point(1_700_003_600_000L, 1),
                            new Point(1_700_007_200_000L, 0),
                            new Point(1_700_010_800_000L, 1))),
                    new Series(Map.of("name", "官网首页"), List.of(
                            new Point(1_700_000_000_000L, 1),
                            new Point(1_700_003_600_000L, 0))));
        };

        Map<String, Object> body = service().status();

        List<Map<String, Object>> list = items(body);
        assertEquals(2, list.size());
        assertEquals(50.0, list.get(0).get("uptime"), "同名多序列取最差可用率");
        assertEquals(-1.0, list.get(1).get("uptime"));
        assertEquals("up", body.get("overall"));

        vm.instant.put("dial_test_up", List.of(
                series("官网首页", 1, 1_700_000_000_000L),
                series("内部后台", 0, 1_700_000_000_000L)));
        Map<String, Object> partial = service().status();
        assertEquals("partial", partial.get("overall"));
        assertEquals(now.get() - 86_400_000L, vm.rangeStart);
        assertEquals(now.get(), vm.rangeEnd);
        assertEquals(3_600_000L, vm.rangeStep);
    }

    @Test
    void tsdbUnavailableReportsUnknownNotFailure() {
        store.create(task("官网首页", "https", "a", true, true));
        vm.failInstant = true;

        Map<String, Object> body = service().status();

        assertEquals("unknown", body.get("overall"));
        Map<String, Object> item = items(body).get(0);
        assertEquals("unknown", item.get("status"));
        assertEquals(-1.0, item.get("uptime"));
        assertEquals(0L, item.get("lastCheckAt"));
    }

    @Test
    void noPublicTasksIsEmptyUnknown() {
        store.create(task("内部后台", "http", "b", true, false));

        Map<String, Object> body = service().status();

        assertEquals("unknown", body.get("overall"));
        assertTrue(items(body).isEmpty());
    }

    private static Series series(String name, double value, long ts) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("name", name);
        return new Series(labels, List.of(new Point(ts, value)));
    }

    private interface RangeHandler {
        List<Series> query(String metric, Map<String, String> labels);
    }

    private static final class StubVm extends VmQueryClient {
        final Map<String, List<Series>> instant = new LinkedHashMap<>();
        boolean failInstant;
        RangeHandler rangeHandler = (m, l) -> List.of();
        long rangeStart;
        long rangeEnd;
        long rangeStep;
        final List<String> rangeQueries = new ArrayList<>();

        StubVm() {
            super("http://127.0.0.1:1", "/query", "/query_range", 1);
        }

        @Override
        public List<Series> queryInstant(String node, String metric, Map<String, String> labels) {
            if (failInstant) {
                throw new RuntimeException("时序库不可用");
            }
            return instant.getOrDefault(metric, List.of());
        }

        @Override
        public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                       long startMs, long endMs, long stepMs) {
            rangeQueries.add(metric + "|" + labels.get("name"));
            rangeStart = startMs;
            rangeEnd = endMs;
            rangeStep = stepMs;
            return rangeHandler.query(metric, labels);
        }
    }
}
