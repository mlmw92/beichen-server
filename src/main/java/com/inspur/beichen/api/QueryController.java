package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标区间/即时查询接口：校验指标名、时间跨度、节点冲突与资源范围，
 * 支持 labels.* / labels / instance 标签过滤，受限身份仅返回范围内节点序列。
 */
@RestController
public class QueryController {

    /** 查询时间跨度上限：7 天。 */
    private static final long MAX_RANGE_SPAN_MS = 7L * 24 * 3600 * 1000;

    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 节点注册表，用于把节点映射到分组以校验范围。 */
    private final NodeRegistry nodes;

    /** 注入时序库客户端与节点注册表。 */
    public QueryController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    /**
     * 区间查询：metric 必填且为合法指标名，start/end 为毫秒时间戳且 end&gt;start，跨度不超过 7 天；
     * 未传 step 或 step&lt;=0 时按跨度/300 自动选择（最小 60 秒），显式 step 需在 1 秒到跨度之间。
     * 支持 node / labels.node / labels.* / labels(逗号) / instance 过滤，冲突目标返回 400。
     */
    @GetMapping("/api/v1/query/range")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> range(@RequestParam MultiValueMap<String, String> params,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String metric = MetricQuerySupport.first(params, "metric");
        if (!MetricQuerySupport.METRIC_NAME.matcher(metric).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 不是合法的指标名"));
        }
        Long start = parseLong(MetricQuerySupport.first(params, "start"));
        Long end = parseLong(MetricQuerySupport.first(params, "end"));
        if (start == null || end == null || start <= 0 || end <= start) {
            return ResponseEntity.badRequest().body(Map.of("error", "start/end 必须为合法毫秒时间戳且 end>start"));
        }
        if (end - start > MAX_RANGE_SPAN_MS) {
            return ResponseEntity.badRequest().body(Map.of("error", "查询时间跨度不能超过 7 天"));
        }
        String rawStep = MetricQuerySupport.first(params, "step");
        Long parsedStep = null;
        if (!rawStep.isEmpty()) {
            parsedStep = parseLong(rawStep);
            if (parsedStep == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "step 必须为合法毫秒数"));
            }
        }
        long actualStep = parsedStep == null || parsedStep <= 0
                ? Math.max(60000, (end - start) / 300) : parsedStep;
        if (actualStep < 1000 || actualStep > end - start) {
            return ResponseEntity.badRequest().body(Map.of("error", "step 必须在 1 秒到查询跨度之间"));
        }

        MetricQuerySupport.Result parsed = MetricQuerySupport.parseTarget(params);
        if (!parsed.ok()) {
            return ResponseEntity.badRequest().body(Map.of("error", parsed.error()));
        }
        MetricQuerySupport.Target target = parsed.target();
        if (!target.node().isEmpty() && !MetricQuerySupport.nodeInScope(p, nodes, target.node())) {
            return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
        }
        // 受限用户没有任何可见节点时直接跳过存储查询。
        if (p != null && !p.isGlobal() && target.node().isEmpty()
                && !MetricQuerySupport.hasVisibleNode(p, nodes)) {
            return ResponseEntity.ok(Map.of("series", List.of()));
        }
        List<Series> series;
        try {
            series = vm.queryRange(target.node(), metric, target.labels(), start, end, actualStep);
        } catch (RuntimeException e) {
            return ResponseEntity.status(500).body(Map.of("error", "查询失败"));
        }
        series = MetricQuerySupport.visibleSeries(p, nodes, target.node(), series);
        return ResponseEntity.ok(Map.of("series", series));
    }

    /** 即时查询：返回最新点（point）与完整序列（series）；支持标签过滤与受限范围序列过滤。 */
    @GetMapping("/api/v1/query/latest")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> latest(@RequestParam MultiValueMap<String, String> params,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String metric = MetricQuerySupport.first(params, "metric");
        if (!MetricQuerySupport.METRIC_NAME.matcher(metric).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 不是合法的指标名"));
        }
        MetricQuerySupport.Result parsed = MetricQuerySupport.parseTarget(params);
        if (!parsed.ok()) {
            return ResponseEntity.badRequest().body(Map.of("error", parsed.error()));
        }
        MetricQuerySupport.Target target = parsed.target();
        if (target.node().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "node and metric required"));
        }
        if (!MetricQuerySupport.nodeInScope(p, nodes, target.node())) {
            return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
        }
        List<Series> series;
        try {
            series = vm.queryInstant(target.node(), metric, target.labels());
        } catch (RuntimeException e) {
            return ResponseEntity.status(500).body(Map.of("error", "查询失败"));
        }
        series = MetricQuerySupport.visibleSeries(p, nodes, target.node(), series);
        Object point = null;
        if (!series.isEmpty() && series.get(0).points() != null && !series.get(0).points().isEmpty()) {
            point = series.get(0).points().get(series.get(0).points().size() - 1);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("point", point);
        body.put("series", series);
        return ResponseEntity.ok(body);
    }

    /** 解析十进制长整数，空串或格式错误返回 null。 */
    private static Long parseLong(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
