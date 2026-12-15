package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 指标区间/即时查询接口：校验指标名、时间跨度与节点资源范围。 */
@RestController
public class QueryController {

    /** 允许的指标名格式（Prometheus 指标名规则，长度不超过 200）。 */
    private static final Pattern METRIC_NAME = Pattern.compile("^[a-zA-Z_:][a-zA-Z0-9_:]{0,199}$");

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
     * 区间查询：metric 必填，start/end 为毫秒时间戳且 end&gt;start，跨度不超过 7 天；
     * 未传 step 时按跨度/300 自动选择（最小 60 秒），显式 step 需在 1 秒到跨度之间。
     */
    @GetMapping("/api/v1/query/range")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> range(@RequestParam String metric,
                                   @RequestParam(required = false) String node,
                                   @RequestParam long start,
                                   @RequestParam long end,
                                   @RequestParam(required = false) Long step,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        if (!METRIC_NAME.matcher(metric == null ? "" : metric).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 不是合法的指标名"));
        }
        if (start <= 0 || end <= start) {
            return ResponseEntity.badRequest().body(Map.of("error", "start/end 必须为合法毫秒时间戳且 end>start"));
        }
        if (end - start > 7L * 24 * 3600 * 1000) {
            return ResponseEntity.badRequest().body(Map.of("error", "查询时间跨度不能超过 7 天"));
        }
        if (p != null && !p.isGlobal() && !allowed(p, node)) {
            return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
        }
        long actualStep = step == null || step <= 0 ? Math.max(60000, (end - start) / 300) : step;
        if (actualStep < 1000 || actualStep > end - start) {
            return ResponseEntity.badRequest().body(Map.of("error", "step 必须在 1 秒到查询跨度之间"));
        }
        List<Series> series = vm.queryRange(node, metric, Map.of(), start, end, actualStep);
        return ResponseEntity.ok(Map.of("series", series));
    }

    /** 即时查询：返回最新点（point）与完整序列（series）；受限身份需能访问目标节点。 */
    @GetMapping("/api/v1/query/latest")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> latest(@RequestParam String metric,
                                    @RequestParam String node,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        if (!METRIC_NAME.matcher(metric == null ? "" : metric).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 不是合法的指标名"));
        }
        if (p != null && !p.isGlobal() && !allowed(p, node)) {
            return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
        }
        List<Series> series = vm.queryInstant(node, metric, Map.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("point", series.isEmpty() || series.get(0).points().isEmpty()
                ? null : series.get(0).points().get(series.get(0).points().size() - 1));
        body.put("series", series);
        return ResponseEntity.ok(body);
    }

    /** 判断当前身份是否能访问指定节点：节点必须存在且属于其可见分组。 */
    private boolean allowed(AuthPrincipal p, String node) {
        if (node == null || node.isBlank()) {
            return false;
        }
        Node n = nodes.get(node).orElse(null);
        return n != null && p.canAccessGroup(n.group);
    }
}
