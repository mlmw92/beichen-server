package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 历史指标 CSV 导出：GET /api/v1/metrics/export。
 *
 * <p>多序列输出长表 {@code timestamp,labels,value}，单序列简化为 {@code timestamp,value}；
 * 响应带 UTF-8 BOM，单元格做公式注入消毒并按 RFC 4180 转义。</p>
 */
@RestController
public class MetricsExportController {

    /** 导出时间跨度上限：7 天。 */
    private static final long MAX_SPAN_MS = 7L * 24 * 3600 * 1000;
    /** CSV 时间格式。 */
    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 节点注册表，用于范围过滤。 */
    private final NodeRegistry nodes;

    /** 注入时序库客户端与节点注册表。 */
    public MetricsExportController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    /**
     * 导出指标 CSV。
     * 参数：metric 必填；start/end 毫秒时间戳且 end&gt;start，跨度不超过 7 天；
     * step 可选（缺省约 300 点，最小 1 秒）；node / instance / labels=k=v,... / labels.* 为过滤条件。
     * 受限身份只导出范围内节点的序列，无可见节点时仅返回表头且不查询时序库。
     */
    @GetMapping("/api/v1/metrics/export")
    @RequirePermission("metrics:export")
    public ResponseEntity<?> export(@RequestParam MultiValueMap<String, String> params,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String metric = MetricQuerySupport.first(params, "metric");
        if (metric.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 必填"));
        }
        if (!MetricQuerySupport.METRIC_NAME.matcher(metric).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "metric 不是合法的指标名"));
        }
        Long start = parseLong(MetricQuerySupport.first(params, "start"));
        Long end = parseLong(MetricQuerySupport.first(params, "end"));
        if (start == null || end == null || start <= 0 || end <= 0 || end <= start) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "start/end 必填且 end>start（毫秒时间戳）"));
        }
        if (end - start > MAX_SPAN_MS) {
            return ResponseEntity.badRequest().body(Map.of("error", "导出时间跨度上限为 7 天"));
        }
        long step = parseLongLenient(MetricQuerySupport.first(params, "step"));
        if (step <= 0) {
            step = Math.max(1000, (end - start) / 300);
        }

        MetricQuerySupport.Result parsed = MetricQuerySupport.parseTarget(params);
        if (!parsed.ok()) {
            return ResponseEntity.badRequest().body(Map.of("error", parsed.error()));
        }
        MetricQuerySupport.Target target = parsed.target();
        if (!target.node().isEmpty() && !MetricQuerySupport.nodeInScope(p, nodes, target.node())) {
            return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
        }
        // 受限用户没有任何可见节点：不查询存储，只返回标题行。
        if (p != null && !p.isGlobal() && target.node().isEmpty()
                && !MetricQuerySupport.hasVisibleNode(p, nodes)) {
            return csvResponse(metric, start, end, List.of());
        }

        List<Series> series;
        try {
            series = vm.queryRange(target.node(), metric, target.labels(), start, end, step);
        } catch (RuntimeException e) {
            return ResponseEntity.status(500).body(Map.of("error", "查询失败: " + e.getMessage()));
        }
        series = MetricQuerySupport.visibleSeries(p, nodes, target.node(), series);
        return csvResponse(metric, start, end, series);
    }

    /** 构造 CSV 响应：带 UTF-8 BOM、RFC 4180 转义与公式注入消毒。 */
    private static ResponseEntity<byte[]> csvResponse(String metric, long start, long end, List<Series> series) {
        boolean multi = series.size() > 1;
        StringBuilder csv = new StringBuilder();
        if (multi) {
            appendCsvRow(csv, List.of("timestamp", "labels", "value"));
        } else {
            appendCsvRow(csv, List.of("timestamp", "value"));
        }
        for (Series s : series) {
            if (s == null || s.points() == null) {
                continue;
            }
            for (Point pt : s.points()) {
                String time = CSV_TIME.format(
                        LocalDateTime.ofInstant(Instant.ofEpochMilli(pt.timestamp()), ZoneId.systemDefault()));
                if (multi) {
                    appendCsvRow(csv, List.of(time, labelString(s.labels()), formatNumber(pt.value())));
                } else {
                    appendCsvRow(csv, List.of(time, formatNumber(pt.value())));
                }
            }
        }
        byte[] body = csv.toString().getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[3 + body.length];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        String filename = "metric_" + metric + "_" + start + "_" + end + ".csv";
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .header("Content-Disposition", "attachment; filename=" + filename)
                .body(withBom);
    }

    /** 把标签集序列化为可读字符串（按 key 排序，排除内部 __name__）。 */
    static String labelString(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return "";
        }
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> e : labels.entrySet()) {
            if (!"__name__".equals(e.getKey())) {
                sorted.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
            }
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(e.getKey()).append('=').append(e.getValue());
        }
        return out.toString();
    }

    /** 按 Go FormatFloat(v,'g',6,64) 的口径格式化数值：6 位有效数字，必要时使用科学计数法。 */
    static String formatNumber(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == 0) {
            return "0";
        }
        BigDecimal rounded = new BigDecimal(value)
                .round(new MathContext(6, RoundingMode.HALF_EVEN))
                .stripTrailingZeros();
        int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent < -4 || exponent >= 6) {
            String digits = rounded.unscaledValue().abs().toString();
            StringBuilder mantissa = new StringBuilder();
            mantissa.append(digits.charAt(0));
            String rest = digits.substring(1).replaceAll("0+$", "");
            if (!rest.isEmpty()) {
                mantissa.append('.').append(rest);
            }
            String sign = exponent < 0 ? "-" : "+";
            int absExp = Math.abs(exponent);
            String expText = absExp < 10 ? "0" + absExp : String.valueOf(absExp);
            return (rounded.signum() < 0 ? "-" : "") + mantissa + "e" + sign + expText;
        }
        return rounded.toPlainString();
    }

    /** 写一行 CSV，逐格消毒公式前缀并按 RFC 4180 转义。 */
    private static void appendCsvRow(StringBuilder out, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(csvCell(cells.get(i)));
        }
        out.append('\n');
    }

    /** 单个 CSV 单元格：防公式注入 + 引号转义。 */
    private static String csvCell(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw;
        if (!s.isEmpty()) {
            char first = s.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@'
                    || first == '\t' || first == '\r') {
                s = "'" + s;
            }
        }
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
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

    /** 解析长整数，非法值回退默认值（与 Go parseInt64 的宽松口径一致）。 */
    private static long parseLongLenient(String value) {
        Long parsed = parseLong(value);
        return parsed == null ? 0L : parsed;
    }
}
