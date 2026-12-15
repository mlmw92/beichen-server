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

/** 日志检索接口：查询日志、查看后端信息与字段目录、生成阈值规则模板。 */
@RestController
public class LogQueryController {

    /** 日志后端客户端。 */
    private final VictoriaLogsClient logs;
    /** 节点注册表（权限过滤用）。 */
    private final NodeRegistry nodes;

    /** 创建 LogQueryController 实例，接收VictoriaLogsClient、NodeRegistry。 */
    public LogQueryController(VictoriaLogsClient logs, NodeRegistry nodes) {
        this.logs = logs;
        this.nodes = nodes;
    }

    /**
     * 检索日志：校验时间范围与长度限制，解析字段/容器过滤条件，按权限收窄节点范围，
     * 解码游标后查询日志后端。
     */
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

    /** 返回日志后端能力与存储探测信息。 */
    @GetMapping("/api/v1/logs/backend")
    @RequirePermission("logs:read")
    public ResponseEntity<?> backend() {
        if (!logs.enabled()) {
            return ResponseEntity.status(503)
                    .body(Map.of("error", "集中日志未启用（未配置 logVictoriaLogs.addr 或初始化失败）"));
        }
        return ResponseEntity.ok(logs.backendInfo());
    }

    /** 返回各日志来源已见过的结构化字段名（未指定来源时取全部来源）。 */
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

    /**
     * 从「检索页看到的一行日志」生成可直接保存的阈值规则模板。
     * 指标名由服务端拼（`<source>_log_<pattern>_total`）：拼错时规则能保存但永远没有数据，
     * 服务端在配置期明确拒绝非法来源名/模式名。
     */
    @GetMapping("/api/v1/logs/rule-template")
    @RequirePermission("logs:read")
    public ResponseEntity<?> ruleTemplate(@RequestParam(required = false) String source,
                                          @RequestParam(required = false) String pattern,
                                          @RequestParam(required = false) String node) {
        source = source == null ? "" : source.trim();
        pattern = pattern == null ? "" : pattern.trim();
        if (!LogValidation.validSource(source)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "来源名不合法（需匹配 ^[a-z][a-z0-9_]{1,31}$）"));
        }
        if (!LogValidation.validPatternName(pattern)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "模式名不合法（会拼进指标名，需匹配 ^[A-Za-z_][A-Za-z0-9_]{0,31}$）"));
        }
        String scopedNode = node == null ? "" : node.trim();
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", "");
        rule.put("name", "日志 " + pattern + "（" + source + "）");
        rule.put("metric", source + "_log_" + pattern + "_total");
        rule.put("operator", ">");
        rule.put("threshold", 0);
        rule.put("for", "5m");
        rule.put("severity", "warning");
        rule.put("group", "");
        rule.put("scope", scopedNode.isEmpty() ? "all" : "specified");
        rule.put("nodes", scopedNode.isEmpty() ? null : List.of(scopedNode));
        rule.put("notify", null);
        rule.put("enabled", true);
        rule.put("silenced", false);
        rule.put("desc", "指标由 Agent 的 logSources[].patterns[].name 产出（每个模式一个独立指标名）。"
                + "模式名改了指标名也会变，规则需同步更新；阈值 0 表示「只要出现该模式就告警」，"
                + "高频日志请按实际速率调高。");
        rule.put("createdAt", 0);
        rule.put("updatedAt", 0);
        return ResponseEntity.ok(rule);
    }

    /** 解析 field=key:value 过滤参数，非法形态或字段名、超上限时抛出 IllegalArgumentException。 */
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

    /** 解析 pods=namespace|pod 过滤参数，非法形态或超上限时抛出 IllegalArgumentException。 */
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

    /** 按逗号拆分并去除空白项。 */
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
