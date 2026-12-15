package com.inspur.beichen.asset;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 资产台账接口：列表、汇总、按自然键/ID 查询、忽略/恢复与类型清单。 */
@RestController
public class AssetController {

    /** 资产存储。 */
    private final AssetStore assets;
    /** 节点注册表（权限过滤用）。 */
    private final NodeRegistry nodes;

    /** 创建 AssetController 实例，接收AssetStore、NodeRegistry。 */
    public AssetController(AssetStore assets, NodeRegistry nodes) {
        this.assets = assets;
        this.nodes = nodes;
    }

    /** 按类型/节点过滤查询资产列表，并按权限过滤不可见资产。 */
    @GetMapping("/api/v1/assets")
    @RequirePermission("assets:read")
    public Map<String, Object> list(@RequestParam(required = false) String type,
                                    @RequestParam(required = false) String node,
                                    @RequestParam(defaultValue = "200") int limit,
                                    @RequestParam(defaultValue = "false") boolean includeIgnored,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<Asset> all = assets.list(type, node, limit, includeIgnored);
        List<Asset> visible = new ArrayList<>();
        for (Asset a : all) {
            if (visible(principal, a)) visible.add(a);
        }
        return Map.of("assets", visible, "total", visible.size());
    }

    /** 资产按类型汇总；非全局主体按可见资产重新统计。 */
    @GetMapping("/api/v1/assets/summary")
    @RequirePermission("assets:read")
    public Map<String, Object> summary(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Map<String, Long> byType = assets.summary();
        long total = 0;
        if (principal == null || principal.isGlobal()) {
            for (long n : byType.values()) total += n;
        } else {
            Map<String, Long> filtered = new LinkedHashMap<>();
            for (Asset a : assets.list(null, null, 1000, false)) {
                if (visible(principal, a)) {
                    filtered.merge(a.typeKey, 1L, Long::sum);
                    total++;
                }
            }
            byType = filtered;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", total);
        body.put("byType", byType);
        return body;
    }

    /** 按类型与自然键查询资产。 */
    @GetMapping("/api/v1/assets/lookup")
    @RequirePermission("assets:read")
    public ResponseEntity<?> lookup(@RequestParam String type, @RequestParam String key,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Long id = assets.findId(type, key);
        if (id == null) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        Asset a = assets.get(id);
        if (a == null || !visible(principal, a)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(a);
    }

    /** 按 ID 查询资产。 */
    @GetMapping("/api/v1/assets/{id}")
    @RequirePermission("assets:read")
    public ResponseEntity<?> get(@PathVariable long id,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        Asset a = assets.get(id);
        if (a == null || !visible(principal, a)) {
            return ResponseEntity.status(404).body(Map.of("error", "资产不存在"));
        }
        return ResponseEntity.ok(a);
    }

    /** 忽略（隐藏）资产，记录原因与操作者。 */
    @PostMapping("/api/v1/assets/{id}/ignore")
    @RequirePermission("assets:write")
    public ResponseEntity<?> ignore(@PathVariable long id, @RequestBody(required = false) IgnoreRequest req,
                                    @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        assets.ignore(id, req == null ? "" : req.reason(), principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 恢复已忽略的资产。 */
    @PostMapping("/api/v1/assets/{id}/restore")
    @RequirePermission("assets:write")
    public ResponseEntity<?> restore(@PathVariable long id) {
        assets.restore(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 返回全部资产类型（内置优先）。 */
    @GetMapping("/api/v1/asset-types")
    @RequirePermission("assets:read")
    public Map<String, Object> types() {
        return Map.of("types", assets.types());
    }

    /** 判断资产所属节点是否对当前主体可见。 */
    private boolean visible(AuthPrincipal p, Asset a) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        Node n = a.node == null ? null : nodes.get(a.node).orElse(null);
        return n != null && p.canAccessGroup(n.group);
    }

    /** 忽略资产请求体。 */
    public record IgnoreRequest(String reason) {
    }
}
