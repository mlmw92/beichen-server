package com.inspur.beichen.alert;

import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警影响面：用指标标签 node / instance 关联资产，给出命中资产、近期变更与关系邻域。
 *
 * <p>参数是标签而不是告警 ID，恢复后的历史告警同样可用。资产范围外或尚未入台账时
 * 返回空列表与可操作说明，而不是 404（补充信息缺失不是错误）。</p>
 */
@RestController
public class AlertImpactController {

    /** 最多关联查询近期变更的资产数量。 */
    private static final int MAX_IMPACT_ASSETS = 3;
    /** 最多返回的变更记录条数。 */
    private static final int MAX_CHANGES = 20;

    /** 资产台账存储。 */
    private final AssetStore assets;
    /** 节点注册表，用于解析节点分组。 */
    private final NodeRegistry nodes;

    /** 创建 AlertImpactController 实例，接收AssetStore、NodeRegistry。 */
    public AlertImpactController(AssetStore assets, NodeRegistry nodes) {
        this.assets = assets;
        this.nodes = nodes;
    }

    /**
     * 查询告警影响面：匹配资产、近期变更与关系拓扑邻域。
     *
     * @param node      告警中的节点标签
     * @param instance  告警中的实例标签
     * @param depth     拓扑跳数（默认 2，上限 3）
     * @param principal 当前登录身份，用于过滤不可见资产
     * @return 影响面信息；无匹配时返回空列表与说明文字
     */
    @GetMapping("/api/v1/alerts/impact")
    @RequirePermission("assets:read")
    public ResponseEntity<?> impact(@RequestParam(required = false) String node,
                                    @RequestParam(required = false) String instance,
                                    @RequestParam(required = false) String depth,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        String nodeLabel = node == null ? "" : node.trim();
        String instanceLabel = instance == null ? "" : instance.trim();
        if (nodeLabel.isEmpty() && instanceLabel.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "需要 node 或 instance"));
        }

        List<Asset> matched = new ArrayList<>();
        Asset host = assets.findHostByName(nodeLabel);
        if (host != null) {
            matched.add(host);
        }
        matched.addAll(assets.instancesByAddr(instanceLabel));

        List<Asset> visible = new ArrayList<>();
        List<Map<String, Object>> views = new ArrayList<>();
        for (Asset a : matched) {
            if (!visible(a, principal)) {
                continue;
            }
            visible.add(a);
            views.add(assetView(a));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("node", nodeLabel);
        body.put("instance", instanceLabel);
        body.put("matched", views);
        body.put("changes", changes(visible));
        body.put("note", note(nodeLabel, instanceLabel, visible.size()));
        if (!visible.isEmpty()) {
            Asset root = visible.stream().filter(a -> AssetStore.TYPE_HOST.equals(a.typeKey))
                    .findFirst().orElse(visible.get(0));
            Map<String, Object> topology = topology(root, parseDepth(depth), principal);
            if (!topology.isEmpty()) {
                body.put("topology", topology);
            }
        }
        return ResponseEntity.ok(body);
    }

    /** 汇总前若干资产的近期变更记录，按时间倒序截断到上限。 */
    private List<Map<String, Object>> changes(List<Asset> visible) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < visible.size() && i < MAX_IMPACT_ASSETS; i++) {
            Asset asset = visible.get(i);
            for (Map<String, Object> record : assets.history(asset.id, MAX_CHANGES)) {
                Map<String, Object> view = new LinkedHashMap<>(record);
                view.put("assetId", asset.id);
                view.put("typeKey", asset.typeKey);
                view.put("naturalKey", asset.naturalKey);
                view.put("name", asset.name);
                out.add(view);
            }
        }
        out.sort(Comparator.comparingLong((Map<String, Object> m) ->
                ((Number) m.get("at")).longValue()).reversed());
        return out.size() > MAX_CHANGES ? new ArrayList<>(out.subList(0, MAX_CHANGES)) : out;
    }

    /** 以根资产为中心获取关系邻域，并按可见性过滤节点与边。 */
    private Map<String, Object> topology(Asset root, int depth, AuthPrincipal principal) {
        Map<String, Object> raw = assets.topology(root.id, depth, 0);
        if (raw.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawNodes = (List<Map<String, Object>>) raw.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawEdges = (List<Map<String, Object>>) raw.get("edges");
        Map<Long, String> keys = new LinkedHashMap<>();
        List<Map<String, Object>> nodeViews = new ArrayList<>();
        for (Map<String, Object> n : rawNodes) {
            String nodeName = (String) n.get("node");
            Asset asset = assets.get(((Number) n.get("id")).longValue());
            if (asset == null || !visible(asset, principal)) {
                continue;
            }
            String key = key((String) n.get("typeKey"), (String) n.get("naturalKey"));
            keys.put(((Number) n.get("id")).longValue(), key);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("key", key);
            view.put("id", n.get("id"));
            view.put("typeKey", n.get("typeKey"));
            view.put("naturalKey", n.get("naturalKey"));
            view.put("name", n.get("name"));
            view.put("node", nodeName == null ? "" : nodeName);
            view.put("root", n.get("root"));
            view.put("depth", n.get("depth"));
            nodeViews.add(view);
        }
        List<Map<String, Object>> edgeViews = new ArrayList<>();
        for (Map<String, Object> e : rawEdges) {
            String from = keys.get(((Number) e.get("fromId")).longValue());
            String to = keys.get(((Number) e.get("toId")).longValue());
            if (from == null || to == null) {
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("from", from);
            view.put("to", to);
            view.put("kind", e.get("kind"));
            view.put("source", e.get("source"));
            edgeViews.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("root", key(root.typeKey, root.naturalKey));
        out.put("depth", raw.get("depth"));
        out.put("truncated", raw.get("truncated"));
        out.put("nodes", nodeViews);
        out.put("edges", edgeViews);
        return out;
    }

    /** 资源范围的两个维度：节点分组 + 业务标签；受限用户任一维度不可见即不出现。 */
    private boolean visible(Asset asset, AuthPrincipal principal) {
        if (principal == null || principal.isGlobal()) {
            return true;
        }
        Node node = asset.node == null || asset.node.isEmpty()
                ? null : nodes.get(asset.node).orElse(null);
        if (node == null || !principal.canAccessGroup(node.group)) {
            return false;
        }
        return assetAllowed(asset, principal);
    }

    /** 业务标签维度：优先取管理标签 asset_labels，旧版 label.<key> 属性兜底。 */
    private static boolean assetAllowed(Asset asset, AuthPrincipal principal) {
        if (principal.scope() == null || !principal.scope().limitsAssets()) {
            return true;
        }
        List<com.inspur.beichen.auth.Scope.AssetScope> selectors =
                principal.scope().effectiveAssetSelectors();
        if (selectors.isEmpty()) {
            return false;
        }
        for (com.inspur.beichen.auth.Scope.AssetScope selector : selectors) {
            String value = asset.labels == null ? null : asset.labels.get(selector.key);
            if (value == null && asset.attrs != null) {
                value = asset.attrs.get("label." + selector.key);
            }
            if (selector.value.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** 把资产转换为前端视图 Map。 */
    private static Map<String, Object> assetView(Asset a) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", a.id);
        view.put("typeKey", a.typeKey);
        view.put("naturalKey", a.naturalKey);
        view.put("name", a.name);
        view.put("node", a.node);
        view.put("attrs", a.attrs);
        view.put("ignored", a.ignored);
        view.put("lastSeenAt", a.lastSeenAt);
        return view;
    }

    /** 生成拓扑节点/边引用的资产键：typeKey|naturalKey。 */
    private static String key(String typeKey, String naturalKey) {
        return (typeKey == null ? "" : typeKey) + "|" + (naturalKey == null ? "" : naturalKey);
    }

    /** 跳数默认 2、上限 3（与 Go 版 DefaultTopologyDepth / MaxTopologyDepth 一致）。 */
    private static int parseDepth(String value) {
        try {
            if (value == null || value.isBlank()) {
                return 2;
            }
            int parsed = Integer.parseInt(value.trim());
            if (parsed <= 0) {
                return 2;
            }
            return Math.min(parsed, 3);
        } catch (NumberFormatException e) {
            return 2;
        }
    }

    /** 无匹配资产时生成可操作的排查说明；有匹配时返回空字符串。 */
    private static String note(String node, String instance, int matched) {
        if (matched > 0) {
            return "";
        }
        if (!instance.isEmpty() && !node.isEmpty()) {
            return "台账里没有与「节点 " + node + " + 实例 " + instance
                    + "」匹配的资产：资产由 Agent 上报自动建立，实例地址需与台账中的写法一致。";
        }
        if (!instance.isEmpty()) {
            return "台账里没有地址为「" + instance
                    + "」的中间件实例：实例资产的自然键是 <类型>:<地址>，请核对地址写法。";
        }
        return "台账里没有名为「" + node
                + "」的主机资产：主机由 Agent 上报自动建立，若该节点尚未上报则不会出现在台账中。";
    }
}
