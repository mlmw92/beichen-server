package com.inspur.beichen.inspect;

import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置巡检接口。
 *
 * <p>巡检只给结论、不改任何东西，因此读写分离成两个权限点：{@code inspect:read} 看记录与差异项，
 * {@code inspect:run} 触发一次巡检。「期望值（标杆）」来自某个资产的快照，属台账数据维护，
 * 用 {@code assets:write}。</p>
 */
@RestController
public class InspectController {

    /** 巡检服务。 */
    private final InspectService service;
    /** 资产存储。 */
    private final AssetStore assets;

    /** 创建 InspectController 实例，接收InspectService、InspectStore、AssetStore。 */
    public InspectController(InspectService service, InspectStore store, AssetStore assets) {
        this.service = service;
        this.assets = assets;
    }

    /**
     * 触发巡检的请求体；全字段可省（等价于「全部资产、默认关注字段」）。
     *
     * @param type    资产类型过滤
     * @param node    节点过滤
     * @param keyword 关键词过滤
     * @param fields  显式关注字段
     */
    public record RunRequest(String type, String node, String keyword, List<String> fields) {
    }

    /** 立即执行一次配置巡检。 */
    @PostMapping("/api/v1/inspect/runs")
    @RequirePermission("inspect:run")
    public ResponseEntity<?> create(@RequestBody(required = false) RunRequest req,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        RunRequest r = req == null ? new RunRequest(null, null, null, null) : req;
        InspectRun run = service.run(new InspectScope(r.type(), r.node(), r.keyword(), r.fields()),
                principal, principal == null ? "" : principal.username());
        return ResponseEntity.status(201).body(runView(run));
    }

    /** 列出可见的巡检记录。 */
    @GetMapping("/api/v1/inspect/runs")
    @RequirePermission("inspect:read")
    public ResponseEntity<?> runs(@RequestParam(defaultValue = "0") int limit,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (InspectRun run : service.runs(limit, principal)) {
            out.add(runView(run));
        }
        return ResponseEntity.ok(Map.of("runs", out));
    }

    /** 列出某次巡检的差异项（记录不存在或无权返回 404）。 */
    @GetMapping("/api/v1/inspect/runs/{id}/findings")
    @RequirePermission("inspect:read")
    public ResponseEntity<?> findings(@PathVariable long id,
                                      @RequestParam(defaultValue = "0") int limit,
                                      @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                      AuthPrincipal principal) {
        if (id <= 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "巡检记录 ID 无效"));
        }
        List<InspectFinding> found = service.findings(id, limit, principal);
        if (found == null) {
            return ResponseEntity.status(404).body(Map.of("error", "巡检记录不存在"));
        }
        return ResponseEntity.ok(Map.of("findings", found));
    }

    /** 列出可见的基线（标杆资产）设置。 */
    @GetMapping("/api/v1/inspect/baselines")
    @RequirePermission("inspect:read")
    public ResponseEntity<?> baselines(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                       AuthPrincipal principal) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Baseline b : service.baselines(principal)) {
            out.add(baselineView(b));
        }
        return ResponseEntity.ok(Map.of("baselines", out));
    }

    /** 将资产当前快照设为同类资产的基线。 */
    @PostMapping("/api/v1/assets/{id}/baseline")
    @RequirePermission("assets:write")
    public ResponseEntity<?> setBaseline(@PathVariable long id,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal) {
        Asset a = assets.get(id);
        if (a == null || !service.visible(a, principal)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Baseline b = service.setBaseline(id, principal,
                principal == null ? "" : principal.username());
        if (b == null) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(baselineView(b));
    }

    /** 清除资产类型的基线设置。 */
    @DeleteMapping("/api/v1/assets/{id}/baseline")
    @RequirePermission("assets:write")
    public ResponseEntity<?> clearBaseline(@PathVariable long id,
                                           @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                           AuthPrincipal principal) {
        Asset a = assets.get(id);
        if (a == null || !service.visible(a, principal)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        service.clearBaseline(id, principal);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("typeKey", a.typeKey);
        body.put("cleared", true);
        return ResponseEntity.ok(body);
    }

    /** 列出资产的配置快照。 */
    @GetMapping("/api/v1/assets/{id}/snapshots")
    @RequirePermission("assets:read")
    public ResponseEntity<?> snapshots(@PathVariable long id,
                                       @RequestParam(defaultValue = "0") int limit,
                                       @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                       AuthPrincipal principal) {
        Asset a = assets.get(id);
        if (a == null || !service.visible(a, principal)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Snapshot s : service.snapshots(id, limit, principal)) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", s.id());
            view.put("takenAt", s.takenAt());
            out.add(view);
        }
        return ResponseEntity.ok(Map.of("snapshots", out));
    }

    /** 基线对外视图。 */
    private static Map<String, Object> baselineView(Baseline b) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("typeKey", b.typeKey());
        view.put("assetId", b.assetId());
        view.put("assetKey", b.assetKey());
        view.put("setBy", b.setBy());
        view.put("setAt", b.setAt());
        return view;
    }

    /** 巡检记录对外视图。 */
    private static Map<String, Object> runView(InspectRun run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", run.id());
        view.put("scope", run.scope());
        view.put("actor", run.actor());
        view.put("startedAt", run.startedAt());
        view.put("assets", run.assets());
        view.put("baselined", run.baselined());
        view.put("findings", run.findings());
        view.put("truncated", run.truncated());
        return view;
    }
}
