package com.inspur.beichen.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.config.LegacyConfig;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

public class VictoriaLogsClient {

    public static class BackendUnavailableException extends RuntimeException {
        public BackendUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }

        public BackendUnavailableException(String message) {
            super(message);
        }
    }

    public static class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }

    private static final ObjectMapper OM = new ObjectMapper();
    private static final Pattern SIMPLE_FIELD = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    private final String addr;
    private final Duration writeTimeout;
    private final Duration queryTimeout;
    private final HttpClient writeClient;
    private final HttpClient queryClient;

    public VictoriaLogsClient(LegacyConfig.LogVictoriaLogs cfg) {
        this.addr = cfg.addr() == null ? "" : cfg.addr().replaceAll("/+$", "");
        this.writeTimeout = Duration.ofSeconds(Math.max(1, cfg.writeTimeout()));
        this.queryTimeout = Duration.ofSeconds(Math.max(1, cfg.queryTimeout()));
        this.writeClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        this.queryClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    public boolean enabled() {
        return !addr.isBlank();
    }

    public LogHit.AppendResult append(LogBatch b) {
        if (!enabled()) {
            throw new BackendUnavailableException("集中日志未启用");
        }
        if (!LogValidation.validSource(b.source)) {
            throw new BadRequestException("source 名非法");
        }
        LogOrigin origin = LogValidation.normalizeOrigin(b.origin);
        if (LogValidation.invalidOrigin(b.origin)) {
            throw new BadRequestException("容器身份非法");
        }
        String node = LogValidation.normalizeNode(b.node);
        if (node.isEmpty()) {
            throw new BadRequestException("node 为空");
        }
        if (b.lines == null || b.lines.isEmpty()) {
            return new LogHit.AppendResult();
        }
        if (b.lines.size() > LogValidation.MAX_LINES_PER_BATCH) {
            throw new BadRequestException("单批行数超过上限");
        }
        StringBuilder buf = new StringBuilder();
        for (LogLine line : b.lines) {
            long ts = LogValidation.clampTs(line.ts);
            String text = LogValidation.truncate(line.text, LogValidation.MAX_LINE_BYTES);
            Map<String, Object> obj = new LinkedHashMap<>();
            obj.put("_time", Instant.ofEpochMilli(ts).toString());
            obj.put("_msg", text);
            obj.put("node", node);
            obj.put("source", b.source);
            if (line.pattern != null && !line.pattern.isEmpty()) {
                obj.put("pattern", line.pattern);
            }
            if (origin != null) {
                obj.put("k8s_namespace", origin.namespace);
                obj.put("k8s_pod", origin.pod);
                obj.put("k8s_container", origin.container);
            }
            Map<String, String> fields = LogFields.extract(text);
            if (fields != null) {
                for (Map.Entry<String, String> e : fields.entrySet()) {
                    if (e.getKey().equals("_time") || e.getKey().equals("_msg")
                            || e.getKey().equals("node") || e.getKey().equals("source")
                            || e.getKey().equals("pattern") || e.getKey().startsWith("k8s_")) {
                        continue;
                    }
                    obj.put(e.getKey(), e.getValue());
                }
            }
            try {
                buf.append(OM.writeValueAsString(obj)).append('\n');
            } catch (Exception ignored) {
            }
        }
        String url = addr + "/insert/jsonline?_stream_fields=node,source&_time_field=_time&_msg_field=_msg";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(writeTimeout)
                .header("Content-Type", "application/stream+json")
                .POST(HttpRequest.BodyPublishers.ofString(buf.toString(), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = writeClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                if (resp.statusCode() < 500) {
                    throw new BadRequestException("写入日志后端被拒绝: HTTP " + resp.statusCode());
                }
                throw new BackendUnavailableException("写入日志后端失败: HTTP " + resp.statusCode());
            }
            LogHit.AppendResult r = new LogHit.AppendResult();
            r.accepted = b.lines.size();
            return r;
        } catch (BadRequestException | BackendUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new BackendUnavailableException("写入日志后端失败", e);
        }
    }

    public LogHit.Result query(LogQuery q, int skip) {
        if (!enabled()) {
            throw new BackendUnavailableException("集中日志未启用");
        }
        if (q.regex != null && !q.regex.isEmpty()) {
            try {
                Pattern.compile(q.regex);
            } catch (Exception e) {
                throw new BadRequestException("正则非法：" + e.getMessage());
            }
        }
        int limit = q.limit <= 0 ? LogValidation.DEFAULT_LIMIT : Math.min(q.limit, LogValidation.MAX_LIMIT);
        String form = "query=" + enc(buildLogsQL(q))
                + "&start=" + enc(Instant.ofEpochMilli(q.from).toString())
                + "&end=" + enc(Instant.ofEpochMilli(q.to + 1).toString())
                + "&limit=" + (limit + 1)
                + (skip > 0 ? "&offset=" + skip : "")
                + "&timeout=" + queryTimeout.toSeconds() + "s";
        HttpRequest req = HttpRequest.newBuilder(URI.create(addr + "/select/logsql/query"))
                .timeout(queryTimeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = queryClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                if (resp.statusCode() < 500) {
                    throw new BadRequestException("查询被日志后端拒绝: HTTP " + resp.statusCode() + " " + snippet(resp.body()));
                }
                throw new BackendUnavailableException("查询日志后端失败: HTTP " + resp.statusCode());
            }
            List<LogHit> hits = parseLines(resp.body());
            hits.sort(Comparator.comparingLong((LogHit h) -> h.ts).reversed());
            LogHit.Result result = new LogHit.Result();
            if (hits.size() > limit) {
                result.lines = new ArrayList<>(hits.subList(0, limit));
                result.truncated = true;
                result.cursor = encodeCursor(skip + limit);
            } else {
                result.lines = hits;
            }
            return result;
        } catch (BadRequestException | BackendUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new BackendUnavailableException("查询日志后端失败", e);
        }
    }

    public Map<String, Object> backendInfo() {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("fullTextIndex", enabled());
        capabilities.put("fieldIndex", enabled());
        capabilities.put("notes", List.of());

        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("sources", 0);
        storage.put("nodes", 0);
        storage.put("oldestDay", "");
        storage.put("newestDay", "");
        storage.put("bytes", 0);
        storage.put("truncated", false);
        storage.put("probeError", "");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("backend", "victorialogs");
        m.put("capabilities", capabilities);
        m.put("storage", storage);
        return m;
    }

    public List<String> fieldNames() {
        if (!enabled()) {
            return List.of();
        }
        try {
            String form = "query=" + enc("_time:7d") + "&limit=500";
            HttpRequest req = HttpRequest.newBuilder(URI.create(addr + "/select/logsql/field_names"))
                    .timeout(queryTimeout)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = queryClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                return List.of();
            }
            JsonNode root = OM.readTree(resp.body());
            List<String> out = new ArrayList<>();
            for (JsonNode v : root.path("values")) {
                String s = v.path("value").asText("");
                if (!s.isBlank()) out.add(s);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (raw.startsWith("vl:")) {
                return Integer.parseInt(raw.substring(3));
            }
        } catch (Exception ignored) {
        }
        throw new BadRequestException("cursor 非法");
    }

    private static String encodeCursor(int skip) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("vl:" + skip).getBytes(StandardCharsets.UTF_8));
    }

    private static List<LogHit> parseLines(String body) {
        List<LogHit> out = new ArrayList<>();
        for (String line : body.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            try {
                JsonNode obj = OM.readTree(line);
                Long ts = parseTime(obj.get("_time"));
                if (ts == null) continue;
                LogHit hit = new LogHit();
                hit.ts = LogValidation.clampTs(ts);
                hit.node = text(obj, "node");
                hit.source = text(obj, "source");
                hit.pattern = text(obj, "pattern");
                hit.text = LogValidation.truncate(text(obj, "_msg"), LogValidation.MAX_LINE_BYTES);
                hit.fields = LogFields.extract(hit.text);
                String ns = text(obj, "k8s_namespace");
                String pod = text(obj, "k8s_pod");
                String container = text(obj, "k8s_container");
                if (!ns.isEmpty() && !pod.isEmpty() && !container.isEmpty()) {
                    LogHit.LogOriginView o = new LogHit.LogOriginView();
                    o.namespace = ns;
                    o.pod = pod;
                    o.container = container;
                    hit.origin = o;
                }
                out.add(hit);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static Long parseTime(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isNumber()) {
            return unixToMillis(node.asDouble());
        }
        String s = node.asText("").trim();
        if (s.isEmpty()) return null;
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception ignored) {
        }
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (Exception ignored) {
        }
        try {
            return unixToMillis(Double.parseDouble(s));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long unixToMillis(double v) {
        if (v >= 1e17) return (long) (v / 1e6);
        if (v >= 1e14) return (long) (v / 1e3);
        if (v >= 1e11) return (long) v;
        return (long) (v * 1e3);
    }

    private static String text(JsonNode obj, String key) {
        JsonNode n = obj.get(key);
        return n == null || n.isNull() ? "" : n.asText("");
    }

    private static String buildLogsQL(LogQuery q) {
        List<String> parts = new ArrayList<>();
        if (q.regex != null && !q.regex.isEmpty()) {
            parts.add("~" + quote(q.regex));
        } else if (q.keyword != null && !q.keyword.isEmpty()) {
            parts.add("~" + quote(regexQuoteLiteral(q.keyword)));
        }
        if (q.nodes != null && !q.nodes.isEmpty()) {
            parts.add(fieldName("node") + ":in(" + valueList(q.nodes) + ")");
        }
        if (q.sources != null && !q.sources.isEmpty()) {
            parts.add(fieldName("source") + ":in(" + valueList(q.sources) + ")");
        }
        if (q.pods != null && !q.pods.isEmpty()) {
            List<String> alts = new ArrayList<>();
            for (LogQuery.PodFilter p : q.pods) {
                alts.add("(" + fieldName("k8s_namespace") + ":=" + quote(p.namespace())
                        + " AND " + fieldName("k8s_pod") + ":=" + quote(p.pod()) + ")");
            }
            parts.add(String.join(" OR ", alts));
        }
        if (q.fields != null && !q.fields.isEmpty()) {
            List<String> keys = new ArrayList<>(q.fields.keySet());
            Collections.sort(keys);
            for (String k : keys) {
                parts.add(fieldName(k) + ":=" + quote(q.fields.get(k)));
            }
        }
        if (parts.isEmpty()) {
            return "*";
        }
        List<String> wrapped = new ArrayList<>();
        for (String p : parts) {
            wrapped.add("(" + p + ")");
        }
        return String.join(" AND ", wrapped);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String valueList(List<String> values) {
        List<String> out = new ArrayList<>();
        for (String v : values) out.add(quote(v));
        return String.join(",", out);
    }

    private static String fieldName(String name) {
        return SIMPLE_FIELD.matcher(name).matches() ? name : quote(name);
    }

    private static String regexQuoteLiteral(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if ("\\.^$|?*+()[]{}".indexOf(c) >= 0) {
                sb.append('\\');
            }
            switch (c) {
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String snippet(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
