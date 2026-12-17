package com.inspur.beichen.dial;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 服务拨测接口：任务 CRUD 与最近结果聚合。
 *
 * <p>读写权限分离：查看任务与最近结果用 {@code probe:read}，增删改用 {@code probe:write}。
 * latest 的当前状态/延迟优先取调度器记录的内存结果（与失败原因同源），
 * 内存缺失时退回时序库即时值并给兜底原因；24h 可用率与延迟曲线取 range 查询。</p>
 */
@RestController
public class DialController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(DialController.class);
    /** 历史曲线步长（5 分钟）。 */
    private static final long HISTORY_STEP_MS = 300_000L;
    /** 一天毫秒数。 */
    private static final long DAY_MS = 24L * 3600 * 1000;

    /** 任务存储。 */
    private final DialTaskStore store;
    /** 时序查询客户端。 */
    private final VmQueryClient vm;
    /** 时钟。 */
    private final LongSupplier clock;

    /** 创建 DialController 实例，接收DialTaskStore、VmQueryClient。 */
    @org.springframework.beans.factory.annotation.Autowired
    public DialController(DialTaskStore store, VmQueryClient vm) {
        this(store, vm, System::currentTimeMillis);
    }

    /** 创建 DialController 实例，接收DialTaskStore、VmQueryClient、LongSupplier。 */
    public DialController(DialTaskStore store, VmQueryClient vm, LongSupplier clock) {
        this.store = store;
        this.vm = vm;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 列出全部拨测任务。 */
    @GetMapping("/api/v1/dialtest/tasks")
    @RequirePermission("probe:read")
    public ResponseEntity<?> list() {
        return ResponseEntity.ok(Map.of("tasks", store.list()));
    }

    /** 创建拨测任务（忽略请求体 ID 由服务端生成）。 */
    @PostMapping("/api/v1/dialtest/tasks")
    @RequirePermission("probe:write")
    public ResponseEntity<?> create(@RequestBody(required = false) DialTask task) {
        if (task == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid request body"));
        }
        DialTask created = store.create(task.withId(""));
        return ResponseEntity.ok(created);
    }

    /** 更新拨测任务（不存在返回 404）。 */
    @PutMapping("/api/v1/dialtest/tasks/{id}")
    @RequirePermission("probe:write")
    public ResponseEntity<?> update(@PathVariable String id,
                                    @RequestBody(required = false) DialTask task) {
        if (task == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid request body"));
        }
        if (!store.update(task.withId(id))) {
            return ResponseEntity.status(404).body(Map.of("error", "task not found"));
        }
        return ResponseEntity.ok(store.get(id));
    }

    /** 删除拨测任务（不存在返回 404）。 */
    @DeleteMapping("/api/v1/dialtest/tasks/{id}")
    @RequirePermission("probe:write")
    public ResponseEntity<?> delete(@PathVariable String id) {
        if (!store.delete(id)) {
            return ResponseEntity.status(404).body(Map.of("error", "task not found"));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 聚合各任务最近状态：即时 up/latency/cert + 24h 可用率与延迟曲线 + 内存错误原因。 */
    @GetMapping("/api/v1/dialtest/latest")
    @RequirePermission("probe:read")
    public ResponseEntity<?> latest() {
        List<Series> upSeries;
        try {
            upSeries = vm.queryInstant("", "dial_test_up", Map.of());
        } catch (RuntimeException e) {
            LOG.warn("查询拨测结果失败", e);
            return ResponseEntity.ok(Map.of("results", List.of()));
        }
        List<Series> latencySeries = safeInstant("dial_test_latency");
        List<Series> certSeries = safeInstant("dial_test_cert_expiry");

        long histEnd = clock.getAsLong();
        long histStart = histEnd - DAY_MS;
        List<Series> latHist = safeRange("dial_test_latency", histStart, histEnd);
        List<Series> upHist = safeRange("dial_test_up", histStart, histEnd);

        Map<String, List<Map<String, Object>>> histByName = new LinkedHashMap<>();
        for (Series s : latHist) {
            String name = label(s, "name");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            List<Map<String, Object>> points = new ArrayList<>();
            for (Point p : s.points()) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("timestamp", p.timestamp());
                point.put("value", p.value());
                points.add(point);
            }
            histByName.put(name, points);
        }
        Map<String, Double> uptimeByName = new LinkedHashMap<>();
        for (Series s : upHist) {
            String name = label(s, "name");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            int up = 0;
            for (Point p : s.points()) {
                if (p.value() > 0) {
                    up++;
                }
            }
            uptimeByName.put(name, DialResult.round2((double) up / s.points().size() * 100.0));
        }

        // 调度器刚记录的最近结果（内存）比时序库写入更早、且自带失败原因；
        // 用它统一 up/latency/error 三个字段，避免时序库还是上一轮失败样本、
        // 内存已是下一轮成功结果时丢掉原因而显示「未知错误」。
        Map<String, DialResult> lastByName = new LinkedHashMap<>();
        Map<String, DialResult> last = store.lastResults();
        if (!last.isEmpty()) {
            Map<String, String> nameByID = new LinkedHashMap<>();
            for (DialTask t : store.list()) {
                nameByID.put(t.id(), t.name());
            }
            for (Map.Entry<String, DialResult> e : last.entrySet()) {
                String name = nameByID.get(e.getKey());
                if (name != null) {
                    lastByName.put(name, e.getValue());
                }
            }
        }
        Map<String, Map<String, Object>> results = new LinkedHashMap<>();
        List<String> rememberedNames = new ArrayList<>();
        // 只展示当前仍存在的任务：任务删除或改名后，时序库里的旧序列不应继续出现在「最近拨测结果」。
        Set<String> currentNames = new HashSet<>();
        for (DialTask t : store.list()) {
            currentNames.add(t.name());
        }
        for (Series s : upSeries) {
            String name = label(s, "name");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            if (!currentNames.contains(name)) {
                continue;
            }
            Point lastPoint = s.points().get(s.points().size() - 1);
            boolean up = lastPoint.value() > 0;
            DialResult remembered = lastByName.get(name);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("name", name);
            r.put("type", label(s, "type"));
            r.put("target", label(s, "target"));
            if (remembered != null) {
                r.put("up", remembered.up());
                r.put("latency", DialResult.round2(remembered.latency()));
                if (!remembered.up()) {
                    r.put("error", remembered.error().isEmpty() ? "探测失败（原因未记录）" : remembered.error());
                }
                rememberedNames.add(name);
            } else {
                r.put("up", up);
                r.put("latency", 0.0);
                if (!up) {
                    r.put("error", "探测失败（原因未记录）");
                }
            }
            if (lastPoint.timestamp() > 0) {
                r.put("checkedAt", lastPoint.timestamp());
            }
            r.put("uptime", -1.0);
            results.put(name, r);
        }
        for (Series s : latencySeries) {
            String name = label(s, "name");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            Map<String, Object> r = results.get(name);
            if (r != null && !rememberedNames.contains(name)) {
                Point p = s.points().get(s.points().size() - 1);
                r.put("latency", DialResult.round2(p.value()));
            }
        }
        for (Series s : certSeries) {
            String name = label(s, "name");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            Map<String, Object> r = results.get(name);
            if (r != null) {
                Point p = s.points().get(s.points().size() - 1);
                double expiry = DialResult.round2(p.value());
                if (expiry != 0) {
                    r.put("certExpiry", expiry);
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : results.entrySet()) {
            String name = e.getKey();
            Map<String, Object> r = e.getValue();
            Double uptime = uptimeByName.get(name);
            if (uptime != null) {
                r.put("uptime", uptime);
            }
            List<Map<String, Object>> history = histByName.get(name);
            if (history != null && !history.isEmpty()) {
                r.put("latencyHistory", history);
            }
            out.add(r);
        }
        return ResponseEntity.ok(Map.of("results", out));
    }

    /** 容错即时查询（时序库异常返回空列表）。 */
    private List<Series> safeInstant(String metric) {
        try {
            return vm.queryInstant("", metric, Map.of());
        } catch (RuntimeException e) {
            LOG.warn("查询拨测指标失败 metric={}", metric, e);
            return List.of();
        }
    }

    /** 容错区间查询（时序库异常返回空列表）。 */
    private List<Series> safeRange(String metric, long start, long end) {
        try {
            return vm.queryRange("", metric, Map.of(), start, end, HISTORY_STEP_MS);
        } catch (RuntimeException e) {
            LOG.warn("查询拨测历史失败 metric={}", metric, e);
            return List.of();
        }
    }

    /** 读取序列标签（缺失返回空串）。 */
    private static String label(Series s, String key) {
        if (s.labels() == null) {
            return "";
        }
        String v = s.labels().get(key);
        return v == null ? "" : v;
    }
}
