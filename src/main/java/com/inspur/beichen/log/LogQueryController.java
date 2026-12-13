package com.inspur.beichen.log;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
public class LogQueryController {

    private final VictoriaLogsClient logs;
    private final NodeRegistry nodes;

    public LogQueryController(VictoriaLogsClient logs, NodeRegistry nodes) {
        this.logs = logs;
        this.nodes = nodes;
    }

    @GetMapping("/api/v1/logs")
    @RequirePermission("logs:read")
    public ResponseEntity<?> query(@RequestParam(required = false) Long from,
                                   @RequestParam(required = false) Long to,
                                   @RequestParam(required = false) String q,
                                   @RequestParam(required = false) String regex,
                                   @RequestParam(name = "nodes", required = false) String nodesParam,
                                   @RequestParam(name = "sources", required = false) String sourcesParam,
                                   @RequestParam(required = false) List<String> field,
                                   @RequestParam(required = false) List<String> pods,
                                   @RequestParam(defaultValue = "200") int limit,
                                   @RequestParam(required = false) String cursor,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        if (!logs.enabled()) {
            return ResponseEntity.status(503).body(Map.of("error", "集中日志未启用（未配置 logVictoriaLogs.addr 或初始化失败）"));
        }
        long now = System.currentTimeMillis();
        LogQuery query = new LogQuery();
        query.to = to == null ? now : to;
        query.from = from == null ? query.to - 3_600_000L : from;
        if (query.from > query.to) {
            return ResponseEntity.badRequest().body(Map.of("error", "from 不能晚于 to"));
        }
        query.keyword = q;
        if (query.keyword != null && query.keyword.length() > LogValidation.MAX_KEYWORD_LEN) {
            return ResponseEntity.badRequest().body(Map.of("error", "关键词过长（上限 " + LogValidation.MAX_KEYWORD_LEN + " 字符）"));
        }
        query.regex = regex;
        if (query.regex != null && query.regex.length() > LogValidation.MAX_REGEX_LEN) {
            return ResponseEntity.badRequest().body(Map.of("error", "正则过长（上限 " + LogValidation.MAX_REGEX_LEN + " 字符）"));
        }
        query.nodes = splitCsv(nodesParam);
        query.sources = splitCsv(sourcesParam);
        query.limit = limit <= 0 ? LogValidation.DEFAULT_LIMIT : Math.min(limit, LogValidation.MAX_LIMIT);
        try {
            query.fields = parseFields(field);
            query.pods = parsePods(pods);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }

        if (principal != null && !principal.isGlobal()) {
            List<String> visible = new ArrayList<>();
            for (Node n : nodes.listHostNodes()) {
                if (principal.canAccessGroup(n.group)) {
                    visible.add(n.hostname);
                }
            }
            if (query.nodes.isEmpty()) {
                query.nodes = visible;
                if (query.nodes.isEmpty()) {
                    return ResponseEntity.ok(new LogHit.Result());
                }
            } else {
                query.nodes.removeIf(n -> !visible.contains(n));
                if (query.nodes.isEmpty()) {
                    return ResponseEntity.ok(new LogHit.Result());
                }
            }
        }

        int skip;
        try {
            skip = VictoriaLogsClient.decodeCursor(cursor);
        } catch (VictoriaLogsClient.BadRequestException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        try {
            return ResponseEntity.ok(logs.query(query, skip));
        } catch (VictoriaLogsClient.BackendUnavailableException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        } catch (VictoriaLogsClient.BadRequestException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/api/v1/logs/backend")
    @RequirePermission("logs:read")
    public ResponseEntity<?> backend() {
        if (!logs.enabled()) {
            return ResponseEntity.status(503)
                    .body(Map.of("error", "集中日志未启用（未配置 logVictoriaLogs.addr 或初始化失败）"));
        }
        return ResponseEntity.ok(logs.backendInfo());
    }

    @GetMapping("/api/v1/logs/fields")
    @RequirePermission("logs:read")
    public ResponseEntity<?> fields(@RequestParam(name = "sources", required = false) String sourcesParam) {
        if (!logs.enabled()) {
            return ResponseEntity.status(503)
                    .body(Map.of("error", "集中日志未启用（未配置 logVictoriaLogs.addr 或初始化失败）"));
        }
        List<String> sources = splitCsv(sourcesParam);
        if (sources.isEmpty()) {
            sources = logs.sources();
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String source : sources) {
            if (!LogValidation.validSource(source)) {
                continue;
            }
            List<String> names = logs.fieldNames(source);
            if (!names.isEmpty()) {
                out.put(source, names);
            }
        }
        return ResponseEntity.ok(Map.of("fields", out));
    }

    private static Map<String, String> parseFields(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            int colon = item.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("field 需为 key:value 形态（如 field=status:500）");
            }
            String key = item.substring(0, colon).trim();
            String value = item.substring(colon + 1).trim();
            if (key.isEmpty() || value.isEmpty()) {
                throw new IllegalArgumentException("field 需为 key:value 形态（如 field=status:500）");
            }
            if (!LogValidation.validFieldName(key)) {
                throw new IllegalArgumentException("字段名 " + key + " 不合法");
            }
            if (out.size() >= LogValidation.MAX_FIELD_FILTERS) {
                throw new IllegalArgumentException("字段过滤条件过多（上限 " + LogValidation.MAX_FIELD_FILTERS + " 个）");
            }
            out.put(key, value);
        }
        return out;
    }

    private static List<LogQuery.PodFilter> parsePods(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        List<LogQuery.PodFilter> out = new ArrayList<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            int bar = item.indexOf('|');
            if (bar <= 0 || bar == item.length() - 1) {
                throw new IllegalArgumentException("pods 需为 <命名空间>|<Pod> 形态（如 pods=yingzhao-demo|web-1）");
            }
            if (out.size() >= LogValidation.MAX_POD_FILTERS) {
                throw new IllegalArgumentException("容器过滤条件过多（上限 " + LogValidation.MAX_POD_FILTERS + " 个）");
            }
            out.add(new LogQuery.PodFilter(item.substring(0, bar).trim(), item.substring(bar + 1).trim()));
        }
        return out;
    }

    private static List<String> splitCsv(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        for (String part : s.split(",")) {
            String v = part.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }
}
