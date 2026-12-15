package com.inspur.beichen.metrics;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标目录（指标自动发现主入口），同时供告警规则表单的指标选择器使用。
 * 一次请求返回 catalog / categories / alertGroups 三份视图，保证
 * 「告警里能选的指标」与「指标浏览里看到的」永远是同一份数据。
 */
@RestController
public class MetricsCatalogController {

    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 节点注册表，用于范围过滤。 */
    private final NodeRegistry nodes;

    /** 注入查询客户端与节点注册表。 */
    public MetricsCatalogController(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    /** 返回完整指标目录、分类列表与告警选择器视图。 */
    @GetMapping("/api/v1/metrics/catalog")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> catalog() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("catalog", MetricCatalog.listByCategory());
        body.put("categories", MetricCatalog.sortedCategories());
        body.put("alertGroups", MetricCatalog.alertCatalog());
        return ResponseEntity.ok(body);
    }

    /**
     * 当前「有数据上报」的指标，供前端标记在线状态。
     * 逐个指标做即时查询；受限用户只能看到范围内节点的数据。
     */
    @GetMapping("/api/v1/metrics/active")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> active(@RequestParam(required = false) String category,
                                    @RequestParam(required = false) String node,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        String target = node == null ? "" : node.trim();
        boolean restricted = p != null && !p.isGlobal();
        if (restricted && !target.isEmpty()) {
            Node n = nodes.get(target).orElse(null);
            if (n == null || !p.canAccessGroup(n.group)) {
                return ResponseEntity.status(403).body(Map.of("error", "无权访问该节点"));
            }
        }
        // 受限用户没有任何可见节点时直接跳过存储查询，全部标记未上线。
        boolean skipStorage = restricted && target.isEmpty() && !hasVisibleNode(p);

        List<Map<String, Object>> items = new ArrayList<>();
        for (MetricMeta m : MetricCatalog.all()) {
            if (category != null && !category.isBlank() && !category.equals(m.category())) {
                continue;
            }
            boolean active = false;
            if (!skipStorage) {
                try {
                    List<Series> series = vm.queryInstant(target.isEmpty() ? null : target, m.name(), Map.of());
                    active = restricted ? anyVisibleSeries(p, target, series) : !series.isEmpty();
                } catch (RuntimeException ignored) {
                    // 与 Go 版一致：单条指标查询失败按未上线处理，不影响整表。
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", m.name());
            item.put("active", active);
            items.add(item);
        }
        return ResponseEntity.ok(Map.of("items", items));
    }

    /** 判断受限身份是否存在至少一个分组内可见的主机节点。 */
    private boolean hasVisibleNode(AuthPrincipal p) {
        for (Node n : nodes.listHostNodes()) {
            if (n.group != null && !n.group.isEmpty() && p.canAccessGroup(n.group)) {
                return true;
            }
        }
        return false;
    }

    /** 判断返回序列中是否至少有一条属于当前身份可见分组的节点。 */
    private boolean anyVisibleSeries(AuthPrincipal p, String target, List<Series> series) {
        for (Series s : series) {
            String name = s.labels().get("node");
            if (name == null || name.isEmpty()) {
                continue;
            }
            if (!target.isEmpty() && !target.equals(name)) {
                continue;
            }
            Node n = nodes.get(name).orElse(null);
            if (n != null && n.group != null && !n.group.isEmpty() && p.canAccessGroup(n.group)) {
                return true;
            }
        }
        return false;
    }
}
