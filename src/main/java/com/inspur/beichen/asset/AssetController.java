package com.inspur.beichen.asset;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** 资产台账接口：列表/摘要/详情、人工维护、标签、批量、导出、生命周期与配置项模型。 */
@RestController
public class AssetController {

    /** 失联判定阈值：超过 30 分钟未上报视为 missing。 */
    private static final long STALE_THRESHOLD_MS = 30L * 60 * 1000;
    /** 摘要「近 N 天变更」窗口。 */
    private static final long CHANGE_WINDOW_MS = 7L * 24 * 3600 * 1000;
    /** 单次批量维护资产上限。 */
    private static final int MAX_BATCH_ASSETS = 200;
    /** 单次导出资产上限。 */
    private static final int MAX_EXPORT_ASSETS = 20000;
    /** 批量动作与界面文案。 */
    private static final Map<String, String> BATCH_OPS = Map.of(
            "owner", "转派责任人",
            "ownerClear", "清除责任人",
            "labels", "打标签",
            "ignore", "忽略（从台账隐藏）",
            "restore", "恢复（重新纳入台账）");
    /** CSV 时间格式。 */
    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 导出文件名时间格式。 */
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 资产存储。 */
    private final AssetStore assets;
    /** 节点注册表（权限过滤用）。 */
    private final NodeRegistry nodes;
    /** 审计存储（可空）。 */
    private final AuditStore audit;

    /** 创建 AssetController 实例，接收资产存储、节点注册表与审计存储。 */
    @Autowired
    public AssetController(AssetStore assets, NodeRegistry nodes, AuditStore audit) {
        this.assets = assets;
        this.nodes = nodes;
        this.audit = audit;
    }

    /** 无审计依赖的简化构造器（测试用）。 */
    public AssetController(AssetStore assets, NodeRegistry nodes) {
        this(assets, nodes, null);
    }

    /** 按筛选条件分页查询资产列表，资源范围下推到查询条件。 */
    @GetMapping("/api/v1/assets")
    @RequirePermission("assets:read")
    public ResponseEntity<?> list(@RequestParam Map<String, String> params,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        AssetStore.AssetFilter filter = parseFilter(params, principal);
        List<Asset> items = assets.listFiltered(filter);
        int total = assets.countFiltered(filter);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Asset a : items) {
            if (visible(principal, a)) {
                out.add(assetView(a, filter.staleBefore));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assets", out);
        body.put("total", total);
        return ResponseEntity.ok(body);
    }

    /** 台账健康度摘要：与列表共用同一套筛选条件。 */
    @GetMapping("/api/v1/assets/summary")
    @RequirePermission("assets:read")
    public ResponseEntity<?> summary(@RequestParam Map<String, String> params,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        AssetStore.AssetFilter filter = parseFilter(params, principal);
        AssetStore.Stats stats = assets.stats(filter, System.currentTimeMillis() - CHANGE_WINDOW_MS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", stats.total());
        body.put("missing", stats.missing());
        body.put("noOwner", stats.noOwner());
        body.put("conflict", stats.conflict());
        body.put("changes", stats.changes());
        body.put("ignored", stats.ignored());
        return ResponseEntity.ok(body);
    }

    /** 按「类型 + 自然键」或容器身份精确查询一条资产。 */
    @GetMapping("/api/v1/assets/lookup")
    @RequirePermission("assets:read")
    public ResponseEntity<?> lookup(@RequestParam Map<String, String> params,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        String typeKey = trim(params.get("type"));
        String key = trim(params.get("key"));
        if (key.isEmpty()) {
            String cluster = trim(params.get("cluster"));
            String namespace = trim(params.get("namespace"));
            String name = trim(params.get("name"));
            if (AssetStore.TYPE_POD.equals(typeKey)) {
                if (cluster.isEmpty() || namespace.isEmpty() || name.isEmpty()) {
                    return badRequest("Pod 查询需要 cluster / namespace / name");
                }
                key = cluster + "/" + namespace + "/pod/" + name;
            } else if (AssetStore.TYPE_WORKLOAD.equals(typeKey)) {
                String kind = trim(params.get("kind"));
                if (cluster.isEmpty() || namespace.isEmpty() || kind.isEmpty() || name.isEmpty()) {
                    return badRequest("工作负载查询需要 cluster / namespace / kind / name");
                }
                key = cluster + "/" + namespace + "/" + kind + "/" + name;
            }
        }
        if (typeKey.isEmpty() || key.isEmpty()) {
            return badRequest("缺少 type 或 key 参数");
        }
        Long id = assets.findId(typeKey, key);
        Asset a = id == null ? null : assets.get(id);
        if (a == null || !visible(principal, a)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(Map.of("asset", assetView(a, staleBeforeNow())));
    }

    /** 按 ID 查询资产详情。 */
    @GetMapping("/api/v1/assets/{id}")
    @RequirePermission("assets:read")
    public ResponseEntity<?> get(@PathVariable long id,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                 AuthPrincipal principal) {
        Asset a = assets.get(id);
        if (a == null || !visible(principal, a)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(assetView(a, staleBeforeNow()));
    }

    /** 手工新建资产（人工来源建档，已存在返回 409）。 */
    @PostMapping("/api/v1/assets")
    @RequirePermission("assets:write")
    public ResponseEntity<?> create(@RequestBody(required = false) AssetWriteRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        String typeKey = trim(req.typeKey());
        String naturalKey = trim(req.naturalKey());
        if (typeKey.isEmpty() || naturalKey.isEmpty()) {
            return badRequest("typeKey、naturalKey 为必填项");
        }
        if (assets.findId(typeKey, naturalKey) != null) {
            return ResponseEntity.status(409).body(Map.of("error", "该资产已存在，请改用更新接口"));
        }
        String node = trim(req.node());
        if (node.isEmpty()) {
            if (principal != null && !principal.isGlobal()) {
                return ResponseEntity.status(403).body(Map.of("error", "受限用户必须为资产指定归属节点"));
            }
        } else if (!nodeInScope(principal, node)) {
            return ResponseEntity.status(403).body(Map.of("error", "无权限操作该节点下的资产"));
        }
        Asset created = assets.createManual(typeKey, naturalKey, trim(req.name()), node, req.attrs(),
                actor(principal), requestId(request));
        return ResponseEntity.status(201).body(assetView(created, staleBeforeNow()));
    }

    /** 维护已有资产的人工值（名称、属性写入与恢复采集值）。 */
    @PutMapping("/api/v1/assets/{id}")
    @RequirePermission("assets:write")
    public ResponseEntity<?> update(@PathVariable long id,
                                    @RequestBody(required = false) AssetWriteRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        String node = trim(req.node());
        if (!node.isEmpty() && !node.equals(item.node)) {
            return badRequest("不支持通过本接口变更资产归属节点");
        }
        String name = trim(req.name());
        boolean hasAttrs = req.attrs() != null && !req.attrs().isEmpty();
        boolean hasReset = req.resetAttrs() != null && !req.resetAttrs().isEmpty();
        if (!hasAttrs && !hasReset && (name.isEmpty() || name.equals(item.name))) {
            return badRequest("没有需要更新的内容");
        }
        Asset updated = assets.updateManual(id, name, req.attrs(), req.resetAttrs(),
                actor(principal), requestId(request));
        return ResponseEntity.ok(assetView(updated, staleBeforeNow()));
    }

    /** 资产字段级变更历史（时间倒序）。 */
    @GetMapping("/api/v1/assets/{id}/history")
    @RequirePermission("assets:read")
    public ResponseEntity<?> history(@PathVariable long id,
                                     @RequestParam(defaultValue = "0") int limit,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", item.id);
        body.put("typeKey", item.typeKey);
        body.put("naturalKey", item.naturalKey);
        body.put("records", assets.history(id, limit));
        return ResponseEntity.ok(body);
    }

    /** 维护资产标签：写入/覆盖与删除，返回最新详情视图。 */
    @PutMapping("/api/v1/assets/{id}/labels")
    @RequirePermission("assets:write")
    public ResponseEntity<?> labels(@PathVariable long id,
                                    @RequestBody(required = false) LabelsRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        Asset updated = assets.setLabels(id, req.labels(), req.remove(),
                actor(principal), requestId(request));
        return ResponseEntity.ok(assetView(updated, staleBeforeNow()));
    }

    /** 忽略（隐藏）资产，返回最新详情视图。 */
    @PostMapping("/api/v1/assets/{id}/ignore")
    @RequirePermission("assets:write")
    public ResponseEntity<?> ignore(@PathVariable long id,
                                    @RequestBody(required = false) IgnoreRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Asset updated = assets.ignore(id, req == null ? "" : trim(req.reason()), actor(principal));
        return ResponseEntity.ok(assetView(updated, staleBeforeNow()));
    }

    /** 恢复已忽略的资产，返回最新详情视图。 */
    @PostMapping("/api/v1/assets/{id}/restore")
    @RequirePermission("assets:write")
    public ResponseEntity<?> restore(@PathVariable long id,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Asset updated = assets.restore(id);
        return ResponseEntity.ok(assetView(updated, staleBeforeNow()));
    }

    /** 彻底删除纯人工建档资产（采集资产返回 409）。 */
    @PostMapping("/api/v1/assets/{id}/purge")
    @RequirePermission("assets:write")
    public ResponseEntity<?> purge(@PathVariable long id,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        boolean baselineCleared;
        try {
            baselineCleared = assets.purge(id);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("purged", true);
        body.put("displayId", item.displayId());
        body.put("baselineCleared", baselineCleared);
        return ResponseEntity.ok(body);
    }

    /** 批量维护资产：逐条结论、部分成功不整体回滚、整批写一条审计。 */
    @PostMapping("/api/v1/assets/batch")
    @RequirePermission("assets:write")
    public ResponseEntity<?> batch(@RequestBody(required = false) BatchRequest req,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal,
                                   HttpServletRequest request) {
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        String op = trim(req.op());
        String opLabel = BATCH_OPS.get(op);
        if (opLabel == null) {
            return badRequest("不支持的批量动作（可选 owner / ownerClear / labels / ignore / restore）");
        }
        List<Long> ids = dedupeIds(req.ids());
        if (ids.isEmpty()) {
            return badRequest("必须指定至少一条资产");
        }
        if (ids.size() > MAX_BATCH_ASSETS) {
            return badRequest("一次最多维护 " + MAX_BATCH_ASSETS + " 条资产，当前 " + ids.size() + " 条：请分批处理");
        }
        String validationError = validateBatchOp(op, req);
        if (validationError != null) {
            return badRequest(validationError);
        }
        String actor = actor(principal);
        String requestId = requestId(request);
        List<Map<String, Object>> items = new ArrayList<>();
        int okCount = 0;
        for (Long id : ids) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            Asset cur = assets.get(id);
            if (cur == null || !visible(principal, cur)) {
                item.put("ok", false);
                item.put("error", "资产不存在");
                items.add(item);
                continue;
            }
            item.put("name", displayName(cur));
            item.put("node", cur.node);
            try {
                applyBatchOp(op, cur, req, actor, requestId);
                item.put("ok", true);
                okCount++;
            } catch (RuntimeException e) {
                item.put("ok", false);
                item.put("error", e.getMessage() == null ? "操作失败" : e.getMessage());
            }
            items.add(item);
        }
        int total = items.size();
        int failed = total - okCount;
        recordAudit(principal, request, 200, "batch:" + op,
                "批量" + opLabel + "：目标 " + total + " 条，成功 " + okCount + "、失败 " + failed
                        + reasonSuffix(req.reason()), requestId);
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("op", op);
        batch.put("opLabel", opLabel);
        batch.put("total", total);
        batch.put("ok", okCount);
        batch.put("failed", failed);
        batch.put("items", items);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("batch", batch);
        if (okCount == 0) {
            payload.put("error", "没有任何一条资产被更新（原因见 items）");
            return ResponseEntity.status(409).body(payload);
        }
        return ResponseEntity.ok(payload);
    }

    /** 导出资产清单 CSV（与列表同一套筛选，不分页）。 */
    @GetMapping("/api/v1/assets/export")
    @RequirePermission("assets:export")
    public ResponseEntity<?> export(@RequestParam Map<String, String> params,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        AssetStore.AssetFilter filter = parseFilter(params, principal);
        int total = assets.countFiltered(filter);
        if (total > MAX_EXPORT_ASSETS) {
            return badRequest("命中 " + total + " 条，超过单次导出上限 " + MAX_EXPORT_ASSETS
                    + " 条：请先按类型 / 节点 / 标签缩小范围");
        }
        List<Asset> rows = assets.listAll(filter);
        StringBuilder csv = new StringBuilder();
        appendCsvRow(csv, List.of("资产ID", "名称", "类型", "自然键", "归属节点", "上报状态", "来源", "责任人",
                "标签", "已忽略", "忽略理由", "人工值", "首次发现", "最近上报"));
        for (Asset a : rows) {
            appendCsvRow(csv, List.of(
                    a.displayId(),
                    nullToEmpty(a.name),
                    nullToEmpty(a.typeKey),
                    nullToEmpty(a.naturalKey),
                    nullToEmpty(a.node),
                    statusLabelCsv(a.status(filter.staleBefore)),
                    sourceLabelCsv(a.sourceKind()),
                    a.owner(),
                    formatLabels(a.labels),
                    a.ignored ? "是" : "否",
                    nullToEmpty(a.ignoreReason),
                    formatManualAttrs(a),
                    formatCsvTime(a.createdAt),
                    formatCsvTime(a.lastSeenAt == null ? 0L : a.lastSeenAt)));
        }
        byte[] content = new byte[3 + csv.toString().getBytes(StandardCharsets.UTF_8).length];
        content[0] = (byte) 0xEF;
        content[1] = (byte) 0xBB;
        content[2] = (byte) 0xBF;
        byte[] bodyBytes = csv.toString().getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bodyBytes, 0, content, 3, bodyBytes.length);
        String filename = "assets-" + LocalDateTime.now().format(FILE_TIME) + ".csv";
        recordAudit(principal, request, 200, "export",
                "导出资产清单 " + rows.size() + " 条" + filterSuffix(filter), requestId(request));
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=" + filename)
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(content);
    }

    /** 某标签键的候选取值（按可见节点与业务范围收窄）。 */
    @GetMapping("/api/v1/assets/label-values")
    @RequirePermission("assets:read")
    public ResponseEntity<?> labelValues(@RequestParam(required = false) String key,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal) {
        String k = trim(key);
        if (k.isEmpty()) {
            return badRequest("缺少 key 参数");
        }
        List<String> values = assets.distinctLabelValues(k, allowedNodes(principal), scopeSelectors(principal));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("key", k);
        body.put("values", values);
        return ResponseEntity.ok(body);
    }

    /** 返回全部资产类型的配置项模型与字段画像。 */
    @GetMapping("/api/v1/asset-types")
    @RequirePermission("assets:read")
    public Map<String, Object> types(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        return Map.of("types", assets.typeModels(modelScope(principal), allowedNodes(principal)));
    }

    /** 保存某类型的配置项模型（运行态字段 / 关注字段 / 属性说明）。 */
    @PutMapping("/api/v1/asset-types/{key}")
    @RequirePermission("assets:write")
    public ResponseEntity<?> saveTypeModel(@PathVariable String key,
                                           @RequestBody(required = false) TypeModelRequest req,
                                           @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                           AuthPrincipal principal,
                                           HttpServletRequest request) {
        AssetTypeSchema schema = new AssetTypeSchema();
        if (req != null) {
            schema.runtimeFields = req.runtimeFields();
            schema.focusFields = req.focusFields();
            schema.attrMeta = req.attrMeta();
        }
        try {
            assets.updateTypeModel(key, schema);
        } catch (AssetStore.TypeNotFoundException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        }
        recordAudit(principal, request, 200, "asset_model:update",
                "类型 " + key + "：运行态字段 " + (schema.runtimeFields == null ? 0 : schema.runtimeFields.size())
                        + " 个、关注字段 " + (schema.focusFields == null ? 0 : schema.focusFields.size())
                        + " 个、属性说明 " + (schema.attrMeta == null ? 0 : schema.attrMeta.size()) + " 条",
                requestId(request));
        return ResponseEntity.ok(Map.of("types", assets.typeModels(modelScope(principal), allowedNodes(principal))));
    }

    // ---- 资产关联与拓扑 ----

    /** 关系总览：按（来源类型 × 关系种类 × 目标类型 × 边来源）聚合计数与无边资产数。 */
    @GetMapping("/api/v1/assets/link-stats")
    @RequirePermission("assets:read")
    public ResponseEntity<?> linkStats(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                       AuthPrincipal principal) {
        AssetStore.LinkOverview ov = assets.linkOverview(allowedNodes(principal), scopeSelectors(principal));
        List<Map<String, Object>> groups = new ArrayList<>();
        for (AssetStore.LinkGroup g : ov.groups()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fromType", g.fromType());
            item.put("kind", g.kind());
            item.put("toType", g.toType());
            item.put("source", g.source());
            item.put("count", g.count());
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("fromKey", g.sampleFromKey());
            if (!g.sampleFromName().isEmpty()) {
                sample.put("fromName", g.sampleFromName());
            }
            sample.put("toKey", g.sampleToKey());
            if (!g.sampleToName().isEmpty()) {
                sample.put("toName", g.sampleToName());
            }
            item.put("sample", sample);
            groups.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("groups", groups);
        body.put("totalLinks", ov.totalLinks());
        body.put("assetsWithoutLinks", ov.assetsWithoutLinks());
        return ResponseEntity.ok(body);
    }

    /** 全库关系子图：先按筛选选边、再取两端为节点，范围在 SQL 中下推到两端。 */
    @GetMapping("/api/v1/assets/topology")
    @RequirePermission("assets:read")
    public ResponseEntity<?> topologyByFilter(
            @RequestParam MultiValueMap<String, String> params,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
            AuthPrincipal principal) {
        AssetStore.TopologyFilter filter = new AssetStore.TopologyFilter();
        filter.kinds = validateKinds(paramValues(params, "kind"));
        filter.sources = validateSources(paramValues(params, "source"));
        filter.types = paramValues(params, "type");
        filter.nodes = paramValues(params, "node");
        filter.scopeNodes = allowedNodes(principal);
        filter.labelSelectors = scopeSelectors(principal);
        filter.maxEdges = intParam(params.getFirst("limit"), 0);
        AssetStore.TopologyGraph graph = assets.topologyByFilter(filter);
        Map<Long, String> keys = new LinkedHashMap<>();
        for (AssetStore.TopologyNode n : graph.nodes()) {
            keys.put(n.asset().id, nodeKey(n.asset().typeKey, n.asset().naturalKey));
        }
        long staleBefore = staleBeforeNow();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (AssetStore.TopologyNode n : graph.nodes()) {
            nodes.add(topologyNodeView(n.asset(), n.depth(), n.root(), staleBefore));
        }
        List<Map<String, Object>> edges = topologyEdgeViews(graph.edges(), keys);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodes", nodes);
        body.put("edges", edges);
        body.put("total", graph.total());
        body.put("truncated", graph.truncated());
        return ResponseEntity.ok(body);
    }

    /** 按操作关联 ID 查询本次操作改动的资产字段（跨资产、按发生顺序）。 */
    @GetMapping("/api/v1/assets/changes")
    @RequirePermission("assets:read")
    public ResponseEntity<?> changesByRequest(
            @RequestParam(required = false) String requestId,
            @RequestParam(required = false) String limit,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
            AuthPrincipal principal) {
        String rid = trim(requestId);
        if (rid.isEmpty()) {
            return badRequest("缺少 requestId");
        }
        AssetStore.ChangesByRequestResult result = assets.changesByRequest(rid,
                allowedNodes(principal), scopeSelectors(principal), intParam(limit, 0));
        List<Map<String, Object>> changes = new ArrayList<>();
        for (AssetStore.RequestChange c : result.changes()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.id());
            item.put("assetId", c.assetId());
            item.put("typeKey", c.typeKey());
            item.put("naturalKey", c.naturalKey());
            if (c.name() != null && !c.name().isEmpty()) {
                item.put("name", c.name());
            }
            if (c.node() != null && !c.node().isEmpty()) {
                item.put("node", c.node());
            }
            item.put("field", c.field());
            item.put("old", c.oldValue());
            item.put("new", c.newValue());
            item.put("source", c.source());
            if (c.actor() != null && !c.actor().isEmpty()) {
                item.put("actor", c.actor());
            }
            item.put("kind", c.kind());
            item.put("at", c.at());
            changes.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", rid);
        body.put("changes", changes);
        body.put("truncated", result.truncated());
        return ResponseEntity.ok(body);
    }

    /** 某资产的直接关联（出边 + 入边）与已人工隐藏的边；范围外对端整条剔除。 */
    @GetMapping("/api/v1/assets/{id}/links")
    @RequirePermission("assets:read")
    public ResponseEntity<?> links(@PathVariable long id,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(linksPayload(item, principal));
    }

    /** 人工建立（或认领）一条关联；幂等，已有采集边会升级为 manual。 */
    @PostMapping("/api/v1/assets/{id}/links")
    @RequirePermission("assets:write")
    public ResponseEntity<?> createLink(@PathVariable long id,
                                        @RequestBody(required = false) LinkWriteRequest req,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                        AuthPrincipal principal,
                                        HttpServletRequest request) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        LinkTarget target = decodeLinkTarget(req.toType(), req.toKey(), req.kind(), req.direction());
        ResolvedPeer peer = resolvePeer(target, principal);
        if (peer.error != null) {
            return peer.error;
        }
        long fromId = target.incoming() ? peer.id : item.id;
        long toId = target.incoming() ? item.id : peer.id;
        if (fromId == toId) {
            return badRequest("不能把资产关联到自身");
        }
        assets.linkManual(fromId, toId, target.kind());
        Asset from = target.incoming() ? peer.asset : item;
        Asset to = target.incoming() ? item : peer.asset;
        recordAudit(principal, request, 200, "asset.link.create",
                linkAuditDetail(from, to, target.kind()) + "，source=manual", requestId(request));
        return ResponseEntity.ok(linksPayload(item, principal));
    }

    /** 人工解除一条关联（逻辑删除：删边 + 落抑制记录）；寻址只认查询串。 */
    @DeleteMapping("/api/v1/assets/{id}/links")
    @RequirePermission("assets:write")
    public ResponseEntity<?> deleteLink(@PathVariable long id,
                                        @RequestParam Map<String, String> params,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                        AuthPrincipal principal,
                                        HttpServletRequest request) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Map<String, String> p = params == null ? Map.of() : params;
        LinkTarget target = decodeLinkTarget(p.get("toType"), p.get("toKey"), p.get("kind"), p.get("direction"));
        ResolvedPeer peer = resolvePeer(target, principal);
        if (peer.error != null) {
            return peer.error;
        }
        long fromId = target.incoming() ? peer.id : item.id;
        long toId = target.incoming() ? item.id : peer.id;
        if (fromId == toId) {
            return badRequest("不能把资产关联到自身");
        }
        assets.unlinkManual(fromId, toId, target.kind(), actor(principal));
        Asset from = target.incoming() ? peer.asset : item;
        Asset to = target.incoming() ? item : peer.asset;
        recordAudit(principal, request, 200, "asset.link.delete",
                linkAuditDetail(from, to, target.kind()) + "，suppressed=true，by=" + actor(principal),
                requestId(request));
        return ResponseEntity.ok(linksPayload(item, principal));
    }

    /** 取消人工抑制，允许采集重新建立这条边（幂等）。 */
    @PostMapping("/api/v1/assets/{id}/links/restore")
    @RequirePermission("assets:write")
    public ResponseEntity<?> restoreLink(@PathVariable long id,
                                         @RequestBody(required = false) LinkWriteRequest req,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal,
                                         HttpServletRequest request) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        if (req == null) {
            return badRequest("请求体不是合法 JSON");
        }
        LinkTarget target = decodeLinkTarget(req.toType(), req.toKey(), req.kind(), req.direction());
        ResolvedPeer peer = resolvePeer(target, principal);
        if (peer.error != null) {
            return peer.error;
        }
        long fromId = target.incoming() ? peer.id : item.id;
        long toId = target.incoming() ? item.id : peer.id;
        if (fromId == toId) {
            return badRequest("不能把资产关联到自身");
        }
        assets.restoreDiscovered(fromId, toId, target.kind());
        Asset from = target.incoming() ? peer.asset : item;
        Asset to = target.incoming() ? item : peer.asset;
        recordAudit(principal, request, 200, "asset.link.restore",
                linkAuditDetail(from, to, target.kind()) + "，suppressed=false", requestId(request));
        return ResponseEntity.ok(linksPayload(item, principal));
    }

    /** 以某资产为中心、N 跳以内的关系邻域（范围外节点与边一并剔除）。 */
    @GetMapping("/api/v1/assets/{id}/topology")
    @RequirePermission("assets:read")
    public ResponseEntity<?> assetTopology(@PathVariable long id,
                                           @RequestParam Map<String, String> params,
                                           @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                           AuthPrincipal principal) {
        Asset item = assets.get(id);
        if (item == null || !visible(principal, item)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Map<String, String> p = params == null ? Map.of() : params;
        int depth = intParam(p.get("depth"), 0);
        if (depth <= 0) {
            depth = AssetStore.DEFAULT_TOPOLOGY_DEPTH;
        }
        depth = Math.min(depth, AssetStore.MAX_TOPOLOGY_DEPTH);
        int maxNodes = intParam(p.get("limit"), 0);
        if (maxNodes <= 0) {
            maxNodes = AssetStore.DEFAULT_TOPOLOGY_NODES;
        }
        maxNodes = Math.min(maxNodes, AssetStore.MAX_TOPOLOGY_NODES);
        AssetStore.TopologyResult raw = assets.topologyAround(id, depth, maxNodes);
        Map<Long, String> keys = new LinkedHashMap<>();
        long staleBefore = staleBeforeNow();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (AssetStore.TopologyNode n : raw.nodes()) {
            Asset a = n.asset();
            if (a == null || !visible(principal, a)) {
                continue;
            }
            keys.put(a.id, nodeKey(a.typeKey, a.naturalKey));
            nodes.add(topologyNodeView(a, n.depth(), n.root(), staleBefore));
        }
        List<Map<String, Object>> edges = topologyEdgeViews(raw.edges(), keys);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("root", nodeKey(item.typeKey, item.naturalKey));
        body.put("depth", raw.depth());
        body.put("truncated", raw.truncated());
        body.put("nodes", nodes);
        body.put("edges", edges);
        return ResponseEntity.ok(body);
    }

    // ---- 内部辅助 ----

    /** 组装资产关联载荷：可见的边 + 被人工隐藏的边。 */
    private Map<String, Object> linksPayload(Asset item, AuthPrincipal principal) {
        List<Map<String, Object>> links = new ArrayList<>();
        for (AssetStore.Link l : assets.linksOf(item.id)) {
            boolean incoming = l.toType().equals(item.typeKey) && l.toKey().equals(item.naturalKey);
            String peerType = incoming ? l.fromType() : l.toType();
            String peerKey = incoming ? l.fromKey() : l.toKey();
            Asset peer = peerAsset(peerType, peerKey, principal);
            if (peer == null) {
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", l.id());
            view.put("kind", l.kind());
            view.put("source", l.source());
            view.put("direction", incoming ? "in" : "out");
            view.put("fromType", l.fromType());
            view.put("fromKey", l.fromKey());
            view.put("toType", l.toType());
            view.put("toKey", l.toKey());
            view.put("peerType", peerType);
            view.put("peerKey", peerKey);
            view.put("createdAt", l.createdAt());
            links.add(view);
        }
        List<Map<String, Object>> suppressed = new ArrayList<>();
        for (AssetStore.SuppressedLink sl : assets.suppressedLinksOf(item.id)) {
            boolean incoming = sl.toType().equals(item.typeKey) && sl.toKey().equals(item.naturalKey);
            String peerType = incoming ? sl.fromType() : sl.toType();
            String peerKey = incoming ? sl.fromKey() : sl.toKey();
            if (peerAsset(peerType, peerKey, principal) == null) {
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", sl.kind());
            view.put("direction", incoming ? "in" : "out");
            view.put("peerType", peerType);
            view.put("peerKey", peerKey);
            view.put("createdAt", sl.createdAt());
            view.put("createdBy", sl.createdBy());
            suppressed.add(view);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("links", links);
        payload.put("suppressed", suppressed);
        return payload;
    }

    /** 查找对端资产并判断当前主体是否可见；不存在或不可见返回 null。 */
    private Asset peerAsset(String peerType, String peerKey, AuthPrincipal principal) {
        Long peerId = assets.findId(peerType, peerKey);
        if (peerId == null) {
            return null;
        }
        Asset peer = assets.get(peerId);
        if (peer == null || !visible(principal, peer)) {
            return null;
        }
        return peer;
    }

    /** 校验并解析关联寻址参数（类型、对端、关系种类、方向）。 */
    private static LinkTarget decodeLinkTarget(String toTypeRaw, String toKeyRaw,
                                               String kindRaw, String directionRaw) {
        String kind = trim(kindRaw);
        if (!AssetStore.validLinkKind(kind)) {
            throw new IllegalArgumentException("未知的资产关联类型: " + kindRaw);
        }
        String toType = trim(toTypeRaw);
        String toKey = trim(toKeyRaw);
        if (toType.isEmpty() || toKey.isEmpty()) {
            throw new IllegalArgumentException("必须给出对端资产的 toType 与 toKey");
        }
        String direction = trim(directionRaw);
        boolean incoming;
        if (direction.isEmpty() || "out".equals(direction)) {
            incoming = false;
        } else if ("in".equals(direction)) {
            incoming = true;
        } else {
            throw new IllegalArgumentException("direction 只支持 out / in，实际 " + directionRaw);
        }
        return new LinkTarget(toType, toKey, kind, incoming);
    }

    /** 解析对端资产并做范围校验；对端不存在与不在范围统一返回 404。 */
    private ResolvedPeer resolvePeer(LinkTarget target, AuthPrincipal principal) {
        Long peerId = assets.findId(target.peerType(), target.peerKey());
        Asset peer = peerId == null ? null : assets.get(peerId);
        if (peer == null || !visible(principal, peer)) {
            return new ResolvedPeer(-1, null, ResponseEntity.status(404)
                    .body(Map.of("error", "对端资产不存在或不在可见范围内")));
        }
        return new ResolvedPeer(peer.id, peer, null);
    }

    /** 关联审计明细：两端身份与关系种类。 */
    private static String linkAuditDetail(Asset from, Asset to, String kind) {
        return "from=" + from.typeKey + "|" + from.naturalKey + "，to=" + to.typeKey + "|"
                + to.naturalKey + "，kind=" + kind;
    }

    /** 解析可重复查询参数：去空白并丢弃空项。 */
    private static List<String> paramValues(MultiValueMap<String, String> params, String name) {
        List<String> raw = params == null ? null : params.get(name);
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String v : raw) {
            String s = trim(v);
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** 校验关系种类参数：未知值直接 400，不静默放宽。 */
    private static List<String> validateKinds(List<String> values) {
        for (String v : values) {
            if (!AssetStore.validLinkKind(v)) {
                throw new IllegalArgumentException("未知的关系种类: " + v);
            }
        }
        return values;
    }

    /** 校验关系来源参数：只允许 discovery / manual。 */
    private static List<String> validateSources(List<String> values) {
        for (String v : values) {
            if (!"discovery".equals(v) && !"manual".equals(v)) {
                throw new IllegalArgumentException("未知的关系来源: " + v);
            }
        }
        return values;
    }

    /** 拓扑节点标识：typeKey|naturalKey（与前端寻址一致）。 */
    private static String nodeKey(String typeKey, String naturalKey) {
        return (typeKey == null ? "" : typeKey) + "|" + (naturalKey == null ? "" : naturalKey);
    }

    /** 内置类型中文标题；自定义类型回退为 key。 */
    private static String typeTitle(String typeKey) {
        return switch (typeKey == null ? "" : typeKey) {
            case AssetStore.TYPE_HOST -> "主机";
            case AssetStore.TYPE_MIDDLEWARE -> "中间件实例";
            case AssetStore.TYPE_POD -> "容器（Pod）";
            case AssetStore.TYPE_WORKLOAD -> "工作负载";
            case AssetStore.TYPE_SERVICE -> "K8s 服务";
            case AssetStore.TYPE_MIDDLEWARE_CLUSTER -> "中间件集群";
            default -> typeKey == null ? "" : typeKey;
        };
    }

    /** 把拓扑节点转换为对外视图（字段与 Go 版对齐）。 */
    private static Map<String, Object> topologyNodeView(Asset a, int depth, boolean root, long staleBefore) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("key", nodeKey(a.typeKey, a.naturalKey));
        view.put("id", a.id);
        view.put("typeKey", a.typeKey);
        view.put("typeTitle", typeTitle(a.typeKey));
        view.put("naturalKey", a.naturalKey);
        view.put("name", nullToEmpty(a.name));
        view.put("node", nullToEmpty(a.node));
        view.put("status", a.status(staleBefore));
        String owner = a.owner();
        if (!owner.isEmpty()) {
            view.put("owner", owner);
        }
        if (a.ignored) {
            view.put("ignored", true);
        }
        if (root) {
            view.put("root", true);
        }
        view.put("depth", depth);
        return view;
    }

    /** 把拓扑边转换为对外视图；端点不在节点集合内的边丢弃。 */
    private static List<Map<String, Object>> topologyEdgeViews(List<AssetStore.TopologyEdge> edges,
                                                                Map<Long, String> keys) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AssetStore.TopologyEdge e : edges) {
            String from = keys.get(e.fromId());
            String to = keys.get(e.toId());
            if (from == null || to == null) {
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("from", from);
            view.put("to", to);
            view.put("kind", e.kind());
            view.put("source", e.source());
            out.add(view);
        }
        return out;
    }

    /** 关联寻址解析结果。 */
    private record LinkTarget(String peerType, String peerKey, String kind, boolean incoming) {
    }

    /** 对端解析结果：成功时带资产，失败时带 404 响应。 */
    private record ResolvedPeer(long id, Asset asset, ResponseEntity<?> error) {
    }

    /** 解析列表/摘要/导出共用的筛选参数。 */
    private AssetStore.AssetFilter parseFilter(Map<String, String> params, AuthPrincipal principal) {
        Map<String, String> p = params == null ? Map.of() : params;
        AssetStore.AssetFilter f = new AssetStore.AssetFilter();
        f.typeKey = trim(p.get("type"));
        f.node = trim(p.get("node"));
        f.keyword = trim(p.get("keyword"));
        f.source = trim(p.get("source"));
        f.status = trim(p.get("status"));
        f.ignored = trim(p.get("ignored"));
        if (f.ignored.isEmpty() && boolParam(p.get("includeIgnored"))) {
            f.ignored = AssetStore.IGNORED_WITH;
        }
        if (!f.status.isEmpty() && !List.of("online", "missing", "archived").contains(f.status)) {
            throw new IllegalArgumentException("状态取值不支持（可选 online / missing / archived）");
        }
        if (!f.source.isEmpty() && !List.of("auto", "manual", "mixed").contains(f.source)) {
            throw new IllegalArgumentException("来源取值不支持（可选 auto / manual / mixed）");
        }
        if (!f.ignored.isEmpty() && !List.of(AssetStore.IGNORED_WITH, AssetStore.IGNORED_ONLY).contains(f.ignored)) {
            throw new IllegalArgumentException("ignored 取值不支持（可选 with / only）");
        }
        f.label = trim(p.get("label"));
        f.ownerMissing = boolParam(p.get("ownerMissing"));
        f.conflict = boolParam(p.get("conflict"));
        if (f.typeKey.isEmpty() && f.keyword.isEmpty()) {
            f.excludeTypes = List.of(AssetStore.TYPE_POD, AssetStore.TYPE_WORKLOAD);
        }
        f.nodes = allowedNodes(principal);
        f.labelSelectors = scopeSelectors(principal);
        f.staleBefore = staleBeforeNow();
        f.limit = intParam(p.get("limit"), 0);
        f.offset = intParam(p.get("offset"), 0);
        return f;
    }

    /** 模型页统计范围：只按调用者可见范围收窄，不排除短命类型。 */
    private AssetStore.AssetFilter modelScope(AuthPrincipal principal) {
        AssetStore.AssetFilter f = new AssetStore.AssetFilter();
        f.nodes = allowedNodes(principal);
        f.labelSelectors = scopeSelectors(principal);
        return f;
    }

    /** 单条批量动作，复用单条写方法以保持变更历史与校验口径一致。 */
    private void applyBatchOp(String op, Asset cur, BatchRequest req, String actor, String requestId) {
        switch (op) {
            case "owner" -> assets.updateManual(cur.id, "", Map.of("owner", trim(req.owner())),
                    List.of(), actor, requestId);
            case "ownerClear" -> {
                if (!cur.owner().isEmpty()) {
                    assets.updateManual(cur.id, "", Map.of(), List.of("owner"), actor, requestId);
                }
            }
            case "labels" -> assets.setLabels(cur.id, req.labels(), req.remove(), actor, requestId);
            case "ignore" -> assets.ignore(cur.id, trim(req.reason()), actor);
            case "restore" -> assets.restore(cur.id);
            default -> throw new IllegalArgumentException("不支持的批量动作 " + op);
        }
    }

    /** 批量动作级参数校验；返回错误文案或 null。 */
    private static String validateBatchOp(String op, BatchRequest req) {
        if ("owner".equals(op) && trim(req.owner()).isEmpty()) {
            return "转派责任人必须填写责任人；要清空责任人请选「清除责任人」";
        }
        if ("labels".equals(op)) {
            boolean noLabels = req.labels() == null || req.labels().isEmpty();
            boolean noRemove = req.remove() == null || req.remove().isEmpty();
            if (noLabels && noRemove) {
                return "打标签需要至少一个标签键（写入或删除）";
            }
            if (req.labels() != null) {
                for (String k : req.labels().keySet()) {
                    if (trim(k).isEmpty()) {
                        return "标签键不能为空";
                    }
                }
            }
            if (req.remove() != null) {
                for (String raw : req.remove()) {
                    String k = trim(raw);
                    if (k.isEmpty()) {
                        return "要删除的标签键不能为空";
                    }
                    if (req.labels() != null && req.labels().containsKey(k)) {
                        return "标签 " + k + " 同时出现在写入与删除中";
                    }
                }
            }
        }
        return null;
    }

    /** 去重并丢弃非法 ID，保持调用方顺序。 */
    private static List<Long> dedupeIds(List<Long> ids) {
        List<Long> out = new ArrayList<>();
        if (ids == null) {
            return out;
        }
        Set<Long> seen = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0 && seen.add(id)) {
                out.add(id);
            }
        }
        return out;
    }

    /** 计算资源范围允许的归属节点：null 不限制，空列表表示受限且无可见节点。 */
    private List<String> allowedNodes(AuthPrincipal principal) {
        if (principal == null || principal.isGlobal()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Node n : nodes.listHostNodes()) {
            if (principal.canAccessGroup(n.group)) {
                out.add(n.hostname);
            }
        }
        return out;
    }

    /** 业务标签范围选择器：null 不限制，空列表表示受限且无选择器（恒不可见）。 */
    private static List<AssetStore.LabelSelector> scopeSelectors(AuthPrincipal principal) {
        if (principal == null || principal.scope() == null || !principal.scope().limitsAssets()) {
            return null;
        }
        List<AssetStore.LabelSelector> out = new ArrayList<>();
        for (Scope.AssetScope sel : principal.scope().effectiveAssetSelectors()) {
            out.add(new AssetStore.LabelSelector(sel.key, sel.value));
        }
        return out;
    }

    /** 判断资产是否对当前主体可见：节点分组与业务标签两个维度都要通过。 */
    private boolean visible(AuthPrincipal principal, Asset a) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        if (a.node == null || a.node.isEmpty()) {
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

    /** 判断节点是否在调用者范围内。 */
    private boolean nodeInScope(AuthPrincipal principal, String node) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        Node n = nodes.get(node).orElse(null);
        return n != null && principal.canAccessGroup(n.group);
    }

    /** 把资产转换为对外详情视图（与英招 Go assetView 字段对齐）。 */
    private Map<String, Object> assetView(Asset a, long staleBefore) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", a.id);
        view.put("displayId", a.displayId());
        view.put("typeKey", a.typeKey);
        view.put("naturalKey", a.naturalKey);
        view.put("name", a.name);
        view.put("node", a.node);
        view.put("status", a.status(staleBefore));
        view.put("source", a.sourceKind());
        view.put("owner", a.owner());
        view.put("createdAt", a.createdAt);
        view.put("updatedAt", a.updatedAt);
        view.put("lastSeenAt", a.lastSeenAt == null ? 0L : a.lastSeenAt);
        view.put("manualCount", a.manualCount());
        view.put("conflictCount", a.conflictCount());
        view.put("conflictKeys", a.conflictKeys());

        Map<String, String> values = new LinkedHashMap<>();
        List<Map<String, Object>> attrs = new ArrayList<>();
        for (Asset.AttrDetail d : a.attrDetails) {
            if (d.key != null && d.key.startsWith("label.")) {
                continue; // 旧版 label.* 属性已归入管理标签，不再混进属性列表
            }
            Map<String, Object> av = new LinkedHashMap<>();
            av.put("key", d.key);
            av.put("value", d.value);
            av.put("source", d.source);
            av.put("updatedAt", d.updatedAt);
            if (d.updatedBy != null && !d.updatedBy.isEmpty()) {
                av.put("updatedBy", d.updatedBy);
            }
            attrs.add(av);
            values.put(d.key, d.value);
        }
        view.put("values", values);
        view.put("attrs", attrs);
        view.put("labels", a.labels == null ? Map.of() : a.labels);
        view.put("hasDiscovery", a.hasDiscovery());
        view.put("ignored", a.ignored);
        if (a.ignoreReason != null && !a.ignoreReason.isEmpty()) {
            view.put("ignoreReason", a.ignoreReason);
        }
        if (a.ignoredBy != null && !a.ignoredBy.isEmpty()) {
            view.put("ignoredBy", a.ignoredBy);
        }
        if (a.ignoredAt > 0) {
            view.put("ignoredAt", a.ignoredAt);
        }
        Asset.ContainerIdentity container = a.container();
        if (container != null) {
            Map<String, Object> cv = new LinkedHashMap<>();
            cv.put("cluster", container.cluster());
            cv.put("namespace", container.namespace());
            cv.put("kind", container.kind());
            cv.put("name", container.name());
            view.put("container", cv);
        }
        return view;
    }

    /** 写一条显式审计事件（批量、导出、模型保存）；失败不阻断业务。 */
    private void recordAudit(AuthPrincipal principal, HttpServletRequest request, int status,
                             String action, String detail, String requestId) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.time = Instant.now();
            e.user = principal == null ? "" : principal.username();
            e.method = request == null ? "" : request.getMethod();
            e.path = request == null ? "" : request.getRequestURI();
            e.status = status;
            e.remoteIP = request == null ? "" : request.getRemoteAddr();
            e.succeeded = status < 400;
            e.requestId = requestId;
            e.category = "assets";
            e.action = action;
            e.detail = detail;
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断业务
        }
    }

    /** 取请求关联 ID：优先复用同一请求内已生成的，其次 X-Request-ID 头，最后生成 UUID。 */
    private static String requestId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        Object existing = request.getAttribute("beichen.requestId");
        if (existing instanceof String s && !s.isEmpty()) {
            return s;
        }
        String header = request.getHeader("X-Request-ID");
        String id = header != null && !header.isBlank() ? header.trim() : UUID.randomUUID().toString();
        if (id.length() > 64) {
            id = id.substring(0, 64);
        }
        request.setAttribute("beichen.requestId", id);
        return id;
    }

    /** 取操作人用户名，缺省 anonymous。 */
    private static String actor(AuthPrincipal principal) {
        return principal == null || principal.username() == null || principal.username().isBlank()
                ? "anonymous" : principal.username();
    }

    /** 当前失联判定分界时刻。 */
    private static long staleBeforeNow() {
        return System.currentTimeMillis() - STALE_THRESHOLD_MS;
    }

    /** 资产展示名：无名称时退回自然键。 */
    private static String displayName(Asset a) {
        return a.name == null || a.name.isBlank() ? nullToEmpty(a.naturalKey) : a.name;
    }

    /** 忽略理由审计后缀。 */
    private static String reasonSuffix(String reason) {
        String r = trim(reason);
        return r.isEmpty() ? "" : "（理由：" + r + "）";
    }

    /** 导出筛选条件审计后缀。 */
    private static String filterSuffix(AssetStore.AssetFilter f) {
        List<String> conds = new ArrayList<>();
        if (!trim(f.typeKey).isEmpty()) conds.add("类型=" + f.typeKey);
        if (!trim(f.node).isEmpty()) conds.add("节点=" + f.node);
        if (!trim(f.status).isEmpty()) conds.add("状态=" + f.status);
        if (!trim(f.source).isEmpty()) conds.add("来源=" + f.source);
        if (!trim(f.keyword).isEmpty()) conds.add("关键词=" + f.keyword);
        if (!trim(f.label).isEmpty()) conds.add("标签=" + f.label);
        if (!trim(f.ignored).isEmpty()) conds.add("已忽略=" + f.ignored);
        return conds.isEmpty() ? "（全部）" : "（" + String.join("、", conds) + "）";
    }

    /** 格式化标签为 `k=v; k=v`（按键排序）。 */
    private static String formatLabels(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return "";
        }
        List<String> keys = new ArrayList<>(labels.keySet());
        Collections.sort(keys);
        List<String> parts = new ArrayList<>();
        for (String k : keys) {
            String v = labels.get(k);
            parts.add(v == null || v.isEmpty() ? k : k + "=" + v);
        }
        return String.join("; ", parts);
    }

    /** 只导出人工值（排除责任人）；按键排序。 */
    private static String formatManualAttrs(Asset a) {
        List<String> parts = new ArrayList<>();
        for (Asset.AttrDetail d : a.attrDetails) {
            if (!"manual".equals(d.source) || "owner".equals(d.key)
                    || (d.key != null && d.key.startsWith("label."))) {
                continue;
            }
            parts.add(d.key + "=" + nullToEmpty(d.value));
        }
        Collections.sort(parts);
        return String.join("; ", parts);
    }

    /** 毫秒时间戳格式化为 CSV 可读时间。 */
    private static String formatCsvTime(long ms) {
        if (ms <= 0) {
            return "";
        }
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(CSV_TIME);
    }

    /** 状态内部值转 CSV 中文标签。 */
    private static String statusLabelCsv(String status) {
        return switch (status) {
            case "online" -> "在线";
            case "missing" -> "失联";
            case "archived" -> "归档";
            default -> status;
        };
    }

    /** 来源内部值转 CSV 中文标签。 */
    private static String sourceLabelCsv(String source) {
        return switch (source) {
            case "auto" -> "采集";
            case "manual" -> "人工";
            case "mixed" -> "混合";
            default -> source;
        };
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
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /** 构造 400 错误响应。 */
    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }

    /** 解析布尔查询参数：1 / true / yes（大小写不敏感）为真。 */
    private static boolean boolParam(String raw) {
        String v = trim(raw).toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "yes".equals(v);
    }

    /** 解析非负整数查询参数；非法或负数按默认值处理。 */
    private static int intParam(String raw, int def) {
        String v = trim(raw);
        if (v.isEmpty()) {
            return def;
        }
        try {
            int n = Integer.parseInt(v);
            return n < 0 ? def : n;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** null 安全去首尾空白。 */
    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /** null 转空串。 */
    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 忽略资产请求体。 */
    public record IgnoreRequest(String reason) {
    }

    /** 新建/更新资产请求体。 */
    public record AssetWriteRequest(String typeKey, String naturalKey, String name, String node,
                                    Map<String, String> attrs, List<String> resetAttrs) {
    }

    /** 标签维护请求体。 */
    public record LabelsRequest(Map<String, String> labels, List<String> remove) {
    }

    /** 批量维护请求体。 */
    public record BatchRequest(List<Long> ids, String op, String owner,
                               Map<String, String> labels, List<String> remove, String reason) {
    }

    /** 类型模型保存请求体。 */
    public record TypeModelRequest(List<String> runtimeFields, List<String> focusFields,
                                   Map<String, AssetTypeSchema.AttrMeta> attrMeta) {
    }

    /** 关联写操作请求体（建立与取消抑制共用）。 */
    public record LinkWriteRequest(String toType, String toKey, String kind, String direction) {
    }
}
