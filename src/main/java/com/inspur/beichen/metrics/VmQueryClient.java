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

public class VmQueryClient {

    private final String queryUrl;
    private final String queryRangeUrl;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ObjectMapper om = new ObjectMapper();

    public VmQueryClient(String baseUrl, String queryPath, String queryRangePath, int timeoutSeconds) {
        String base = baseUrl.replaceAll("/+$", "");
        this.queryUrl = base + queryPath;
        this.queryRangeUrl = base + queryRangePath;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                   long startMs, long endMs, long stepMs) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql(node, metric, labels));
        params.put("start", seconds(startMs));
        params.put("end", seconds(endMs));
        params.put("step", String.valueOf(Math.max(1, stepMs / 1000)));
        return getSeries(queryRangeUrl, params, "values");
    }

    public List<Series> queryInstant(String node, String metric, Map<String, String> labels) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql(node, metric, labels));
        return getSeries(queryUrl, params, "value");
    }

    /** 直接执行 PromQL/MetricsQL 表达式（告警规则试运行与校验）。 */
    public List<Series> queryExpr(String expr) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", expr);
        return getSeries(queryUrl, params, "value");
    }

    /**
     * 在指定回看窗口内取每个序列的原始样本（range vector 即时查询）。
     * 告警事件是稀疏样本，普通即时查询的默认回看窗口会漏掉较早的事件。
     */
    public List<Series> queryLookback(String node, String metric, Map<String, String> labels,
                                      Duration lookback) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql(node, metric, labels) + "[" + promDuration(lookback) + "]");
        return getSeries(queryUrl, params, "values");
    }

    /** 毫秒时间戳转秒的十进制字符串；不能用 Double.toString，否则会变成科学计数法导致时序库 422。 */
    private static String seconds(long millis) {
        return java.math.BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString();
    }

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

    private static Point point(JsonNode pair) {
        return new Point((long) (pair.get(0).asDouble() * 1000), pair.get(1).asDouble());
    }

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

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
