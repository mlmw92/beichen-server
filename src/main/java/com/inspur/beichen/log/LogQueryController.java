package com.inspur.beichen.log;

import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** 日志检索接口：查询日志、查看后端信息与字段目录、生成阈值规则模板。 */
@RestController
public class LogQueryController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(LogQueryController.class);
    /** 单页最多解析的资产组合数（与 Go 版一致，避免一次检索变成全表反查）。 */
    private static final int MAX_ASSET_PAIRS = 20;
    /** 内置资产类型标题（与 Go 版 assetTypeTitles 一致；自定义类型退化为 key）。 */
    private static final Map<String, String> TYPE_TITLES = Map.of(
            AssetStore.TYPE_HOST, "主机",
            AssetStore.TYPE_MIDDLEWARE, "中间件实例",
            AssetStore.TYPE_POD, "容器（Pod）",
            AssetStore.TYPE_WORKLOAD, "工作负载",
            AssetStore.TYPE_SERVICE, "K8s 服务",
            AssetStore.TYPE_MIDDLEWARE_CLUSTER, "中间件集群");

    /** 日志后端客户端。 */
    private final VictoriaLogsClient logs;
    /** 节点注册表（权限过滤用）。 */
    private final NodeRegistry nodes;
    /** 资产台账（日志行 → 资产联动映射用，可为 null）。 */
    private final AssetStore assets;

    /** 创建 LogQueryController 实例，接收VictoriaLogsClient、NodeRegistry、AssetStore。 */
    public LogQueryController(VictoriaLogsClient logs, NodeRegistry nodes, AssetStore assets) {
        this.logs = logs;
        this.nodes = nodes;
        this.assets = assets;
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
            LogHit.Result result = logs.query(query, skip);
            attachAssetMaps(result, principal);
            return ResponseEntity.ok(result);
        } catch (VictoriaLogsClient.BackendUnavailableException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        } catch (VictoriaLogsClient.BadRequestException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 为本页日志补充「来源 + 节点 → 资产」与「命名空间 + Pod → 资产」映射。
     * 资产只是补充信息：任何一步失败都降级为没有映射，不影响日志检索结果本身。
     */
    private void attachAssetMaps(LogHit.Result result, AuthPrincipal principal) {
        if (assets == null || result == null || result.lines == null || result.lines.isEmpty()) {
            return;
        }
        Map<String, List<LogHit.AssetRef>> sourceMap = new LinkedHashMap<>();
        Set<String> seenSource = new HashSet<>();
        for (LogHit hit : result.lines) {
            String source = hit.source == null ? "" : hit.source;
            String node = hit.node == null ? "" : hit.node;
            String key = source + "|" + node;
            if (seenSource.contains(key)) {
                continue;
            }
            if (seenSource.size() >= MAX_ASSET_PAIRS) {
                break;
            }
            seenSource.add(key);
            try {
                List<LogHit.AssetRef> refs = assetRefs(principal, assets.assetsByLogSource(source, node));
                if (!refs.isEmpty()) {
                    sourceMap.put(key, refs);
                }
            } catch (RuntimeException e) {
                LOG.warn("日志关联资产失败: source={}, node={}", source, node, e);
            }
        }
        if (!sourceMap.isEmpty()) {
            result.assets = sourceMap;
        }

        Map<String, List<LogHit.AssetRef>> podMap = new LinkedHashMap<>();
        Set<String> seenPod = new HashSet<>();
        for (LogHit hit : result.lines) {
            LogHit.LogOriginView origin = hit.origin;
            if (origin == null || (blank(origin.namespace) && blank(origin.pod) && blank(origin.container))) {
                continue;
            }
            String ns = origin.namespace == null ? "" : origin.namespace;
            String pod = origin.pod == null ? "" : origin.pod;
            String key = ns + "|" + pod;
            if (seenPod.contains(key)) {
                continue;
            }
            if (seenPod.size() >= MAX_ASSET_PAIRS) {
                break;
            }
            seenPod.add(key);
            try {
                List<LogHit.AssetRef> refs = assetRefs(principal, assets.assetsByPod(hit.node, ns, pod));
                if (!refs.isEmpty()) {
                    podMap.put(key, refs);
                }
            } catch (RuntimeException e) {
                LOG.warn("Pod 日志关联资产失败: namespace={}, pod={}", ns, pod, e);
            }
        }
        if (!podMap.isEmpty()) {
            result.podAssets = podMap;
        }
    }

    /** 把资产转为日志页最小引用，并按调用者的节点分组与业务标签范围裁剪。 */
    private List<LogHit.AssetRef> assetRefs(AuthPrincipal principal, List<Asset> items) {
        List<LogHit.AssetRef> out = new ArrayList<>();
        if (items == null) {
            return out;
        }
        for (Asset a : items) {
            if (!assetVisible(principal, a)) {
                continue;
            }
            LogHit.AssetRef ref = new LogHit.AssetRef();
            ref.id = a.id;
            ref.typeKey = a.typeKey;
            String title = TYPE_TITLES.get(a.typeKey);
            ref.typeTitle = title == null || title.isEmpty() ? a.typeKey : title;
            ref.naturalKey = a.naturalKey;
            ref.name = blank(a.name) ? null : a.name;
            ref.node = a.node;
            out.add(ref);
        }
        return out;
    }

    /** 判断资产是否对当前主体可见：节点分组与业务标签两个维度都要通过。 */
    private boolean assetVisible(AuthPrincipal principal, Asset a) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        if (blank(a.node)) {
            return false;
        }
        Node n = nodes.get(a.node).orElse(null);
        if (n == null || !principal.canAccessGroup(n.group)) {
            return false;
        }
        if (principal.scope() == null || !principal.scope().limitsAssets()) {
            return true;
        }
        List<Scope.AssetScope> selectors = principal.scope().effectiveAssetSelectors();
        if (selectors.isEmpty()) {
            return false;
        }
        for (Scope.AssetScope sel : selectors) {
            String value = a.labels == null ? null : a.labels.get(sel.key);
            if (value == null && a.attrs != null) {
                value = a.attrs.get("label." + sel.key);
            }
            if (sel.value.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** 空安全判断字符串是否为空或纯空白。 */
    private static boolean blank(String s) {
        return s == null || s.isBlank();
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
