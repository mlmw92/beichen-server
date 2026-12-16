package com.inspur.beichen.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** 时序库查询客户端：支持区间、即时、原始表达式与回看窗口查询，返回统一 Series 结构。 */
public class VmQueryClient {

    /** 即时查询 URL。 */
    private final String queryUrl;
    /** 区间查询 URL。 */
    private final String queryRangeUrl;
    /** 单次查询超时。 */
    private final Duration timeout;
    /** HTTP 客户端（HTTP/1.1）。 */
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    /** JSON 响应解析器。 */
    private final ObjectMapper om = new ObjectMapper();
    /** 自监控收集器（可选），统计查询次数与失败次数。 */
    private volatile com.inspur.beichen.selfmon.SelfMonitor monitor;

    /** 拼接基础地址与查询路径，并设置超时（秒）。 */
    public VmQueryClient(String baseUrl, String queryPath, String queryRangePath, int timeoutSeconds) {
        String base = baseUrl.replaceAll("/+$", "");
        this.queryUrl = base + queryPath;
        this.queryRangeUrl = base + queryRangePath;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    /** 注入自监控收集器，统计后续查询次数与失败次数。 */
    public void setMonitor(com.inspur.beichen.selfmon.SelfMonitor monitor) {
        this.monitor = monitor;
    }

    /** 包装一次查询调用，成功/失败均计入自监控。 */
    private List<Series> counted(java.util.function.Supplier<List<Series>> call) {
        try {
            List<Series> out = call.get();
            com.inspur.beichen.selfmon.SelfMonitor m = monitor;
            if (m != null) {
                m.addQuery(null);
            }
            return out;
        } catch (RuntimeException e) {
            com.inspur.beichen.selfmon.SelfMonitor m = monitor;
            if (m != null) {
                m.addQuery(e);
            }
            throw e;
        }
    }

    /** 区间查询：按 node/metric/labels 拼 PromQL，时间参数由毫秒转秒，step 向上取整到秒。 */
    public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                   long startMs, long endMs, long stepMs) {
        return counted(() -> {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("query", promql(node, metric, labels));
            params.put("start", seconds(startMs));
            params.put("end", seconds(endMs));
            params.put("step", String.valueOf(Math.max(1, stepMs / 1000)));
            return getSeries(queryRangeUrl, params, "values");
        });
    }

    /** 即时查询：返回每个序列的最新样本（通常只有 1 个点）。 */
    public List<Series> queryInstant(String node, String metric, Map<String, String> labels) {
        return counted(() -> {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("query", promql(node, metric, labels));
            return getSeries(queryUrl, params, "value");
        });
    }

    /** 直接执行 PromQL/MetricsQL 表达式（告警规则试运行与校验）。 */
    public List<Series> queryExpr(String expr) {
        return counted(() -> {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("query", expr);
            return getSeries(queryUrl, params, "value");
        });
    }

    /**
     * 在指定回看窗口内取每个序列的原始样本（range vector 即时查询）。
     * 告警事件是稀疏样本，普通即时查询的默认回看窗口会漏掉较早的事件。
     */
    public List<Series> queryLookback(String node, String metric, Map<String, String> labels,
                                      Duration lookback) {
        return counted(() -> {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("query", promql(node, metric, labels) + "[" + promDuration(lookback) + "]");
            return getSeries(queryUrl, params, "values");
        });
    }

    /** 毫秒时间戳转秒的十进制字符串；不能用 Double.toString，否则会变成科学计数法导致时序库 422。 */
    private static String seconds(long millis) {
        return java.math.BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString();
    }

    /** 把时长格式化为 PromQL 支持的 s/m/h 简写（最小 1 秒）。 */
    private static String promDuration(Duration d) {
        long seconds = Math.max(1, d.toSeconds());
        if (seconds % 3600 == 0) {
            return (seconds / 3600) + "h";
        }
        if (seconds % 60 == 0) {
            return (seconds / 60) + "m";
        }
        return seconds + "s";
    }

    /**
     * 发起查询并解析 data.result：valueField 为 value 时是单点，为 values 时是点数组；
     * 非 2xx 响应抛出 RuntimeException。
     */
    private List<Series> getSeries(String url, Map<String, String> params, String valueField) {
        try {
            String query = params.entrySet().stream()
                    .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                    .reduce((a, b) -> a + "&" + b).orElse("");
            HttpRequest req = HttpRequest.newBuilder(URI.create(url + "?" + query))
                    .timeout(timeout).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new RuntimeException("时序库查询失败: HTTP " + resp.statusCode());
            }
            JsonNode root = om.readTree(resp.body());
            List<Series> out = new ArrayList<>();
            for (JsonNode item : root.path("data").path("result")) {
                Map<String, String> labels = new LinkedHashMap<>();
                item.path("metric").fields().forEachRemaining(e -> labels.put(e.getKey(), e.getValue().asText()));
                List<Point> points = new ArrayList<>();
                JsonNode values = item.path(valueField);
                if (values.isArray()) {
                    // 即时查询的 value 本身就是 [时间戳, 值]；区间查询的 values 是它的数组。
                    if (values.size() == 2 && !values.get(0).isArray()) {
                        points.add(point(values));
                    } else {
                        for (JsonNode v : values) {
                            if (v.isArray() && v.size() == 2) {
                                points.add(point(v));
                            }
                        }
                    }
                }
                out.add(new Series(labels, points));
            }
            return out;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("时序库查询失败", e);
        }
    }

    /** 把 [秒级时间戳, 值] 节点转为毫秒时间戳的 Point。 */
    private static Point point(JsonNode pair) {
        return new Point((long) (pair.get(0).asDouble() * 1000), pair.get(1).asDouble());
    }

    /** 拼接 PromQL 选择器：node 与 labels 作为等值标签，标签值做引号转义。 */
    private static String promql(String node, String metric, Map<String, String> labels) {
        List<String> parts = new ArrayList<>();
        if (node != null && !node.isBlank()) {
            parts.add("node=\"" + escape(node) + "\"");
        }
        if (labels != null) {
            for (Map.Entry<String, String> e : labels.entrySet()) {
                if (!"node".equals(e.getKey())) {
                    parts.add(e.getKey() + "=\"" + escape(e.getValue()) + "\"");
                }
            }
        }
        return parts.isEmpty() ? metric : metric + "{" + String.join(",", parts) + "}";
    }

    /** 转义 PromQL 标签值中的反斜杠与双引号。 */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** URL 编码查询参数。 */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
