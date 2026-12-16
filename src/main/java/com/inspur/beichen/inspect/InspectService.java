package com.inspur.beichen.inspect;

import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 配置巡检：只给结论、不改配置。
 *
 * <p>两层比对：L2 与该资产上一次快照比（新增 / 变更 / 缺失），L3 与同类型标杆比（偏差）。
 * 没有快照 = 数据不足（首次巡检）→ 只建立基线，不产出差异，「未知」不等于「不合规」。</p>
 */
@Service
public class InspectService {

    /** 单次巡检覆盖的资产上限；超限时显式标注 truncated。 */
    static final int MAX_INSPECT_ASSETS = 5000;

    /** 运行态字段：测活与状态翻转这类会自己变的值，进差异清单会淹掉真实配置变更。 */
    static final List<String> DEFAULT_RUNTIME_FIELDS = List.of("up", "status", "uptime", "uptimeSeconds");

    /** 资产存储。 */
    private final AssetStore assets;
    /** 巡检状态存储。 */
    private final InspectStore store;
    /** 节点注册表。 */
    private final NodeRegistry nodes;

    /** 创建 InspectService 实例，接收AssetStore、InspectStore、NodeRegistry。 */
    public InspectService(AssetStore assets, InspectStore store, NodeRegistry nodes) {
        this.assets = assets;
        this.store = store;
        this.nodes = nodes;
    }

    /** 以调用者身份范围执行巡检。 */
    public InspectRun run(InspectScope scope, AuthPrincipal principal, String actor) {
        boolean limited = principal != null && principal.scope() != null
                && principal.scope().limitsAssets();
        return run(scope, allowedNodes(principal),
                limited ? principal.scope().effectiveAssetSelectors() : List.of(), limited, actor);
    }

    /**
     * 以显式的节点 / 业务标签范围执行巡检。
     *
     * <p>周期化巡检用这个入口：实际范围是「保存时的范围快照 ∩ 触发身份的当前范围」，
     * 不能从单个身份反推（快照可能比当前身份更窄）。</p>
     */
    public InspectRun run(InspectScope scope, List<String> allowedNodes,
                          List<Scope.AssetScope> labelSelectors, boolean labelLimited, String actor) {
        long at = System.currentTimeMillis();
        List<Asset> candidates = assets.listForInspect(scope == null ? null : scope.type(),
                scope == null ? null : scope.node(), scope == null ? null : scope.keyword(),
                allowedNodes, MAX_INSPECT_ASSETS + 1);
        boolean truncated = candidates.size() > MAX_INSPECT_ASSETS;
        if (truncated) {
            candidates = new ArrayList<>(candidates.subList(0, MAX_INSPECT_ASSETS));
        }
        List<Asset> inspected = new ArrayList<>();
        for (Asset a : candidates) {
            if (assetAllowed(a, labelSelectors, labelLimited)) {
                inspected.add(a);
            }
        }

        Set<String> pick = pickFields(scope == null ? null : scope.fields());
        String scopeLabel = scopeLabel(scope, allowedNodes);
        List<InspectFinding> findings = new ArrayList<>();
        List<InspectStore.RunMember> members = new ArrayList<>();
        int baselined = 0;

        for (Asset a : inspected) {
            int beforeAsset = findings.size();
            boolean baselinedNow = false;
            Map<String, String> cur = focusFields(a, pick);

            Snapshot prev = store.latestSnapshot(a.id);
            boolean baselineAdvanced = false;
            if (prev == null) {
                baselined++;
                baselinedNow = true;
            } else {
                int before = findings.size();
                for (Map.Entry<String, String> e : cur.entrySet()) {
                    String old = prev.fields().get(e.getKey());
                    if (old == null) {
                        findings.add(finding(a, at, e.getKey(), InspectFinding.KIND_ADDED,
                                InspectFinding.LEVEL_INFO, "", e.getValue(), 0));
                    } else if (!sameValue(old, e.getValue())) {
                        findings.add(finding(a, at, e.getKey(), InspectFinding.KIND_CHANGED,
                                InspectFinding.LEVEL_WARNING, old, e.getValue(), 0));
                    }
                }
                for (Map.Entry<String, String> e : prev.fields().entrySet()) {
                    // 「缺失」这一侧也按**当前**字段计划裁剪：字段移出关注集合后，
                    // 它不该被报成缺失——配置项没被删，只是不再比对了。
                    if (!includes(pick, e.getKey()) || cur.containsKey(e.getKey())) {
                        continue;
                    }
                    findings.add(finding(a, at, e.getKey(), InspectFinding.KIND_MISSING,
                            InspectFinding.LEVEL_CRITICAL, e.getValue(), "", 0));
                }
                baselineAdvanced = findings.size() > before;
            }

            // L3：与该资产类型的标杆比对（标杆资产不与自己比）。
            Baseline bl = store.baselineForType(a.typeKey);
            if (bl != null && bl.assetId() != a.id) {
                Asset owner = assets.get(bl.assetId());
                if (owner != null && inScope(owner, allowedNodes, labelSelectors, labelLimited)) {
                    for (Map.Entry<String, String> e : store.snapshotFields(bl.snapshotId()).entrySet()) {
                        String got = cur.get(e.getKey());
                        if (got != null && !sameValue(e.getValue(), got)) {
                            findings.add(finding(a, at, e.getKey(), InspectFinding.KIND_DEVIATION,
                                    InspectFinding.LEVEL_WARNING, e.getValue(), got, bl.assetId()));
                        }
                    }
                }
            }

            // 快照只在「还没有」或「本资产字段真的变了」时推进：值没变时再存一份
            // 不会提供新信息，只会把快照表刷大。
            if (prev == null || baselineAdvanced) {
                store.recordSnapshot(a.id, at, cur);
            }
            members.add(new InspectStore.RunMember(a.id, a.node, baselinedNow,
                    findings.size() - beforeAsset));
        }

        InspectRun draft = new InspectRun(0, scopeLabel,
                actor == null ? "" : actor, at, inspected.size(), baselined, findings.size(), truncated);
        long runId = store.createRun(draft, members, findings);
        return new InspectRun(runId, scopeLabel, actor == null ? "" : actor, at,
                inspected.size(), baselined, findings.size(), truncated);
    }

    /** 列出调用者可见的巡检记录。 */
    public List<InspectRun> runs(int limit, AuthPrincipal principal) {
        return store.runs(limit, allowedNodes(principal));
    }

    /** 某次巡检的差异项；记录不存在或对调用者不可见时返回 null。 */
    public List<InspectFinding> findings(long runId, int limit, AuthPrincipal principal) {
        List<String> allowedNodes = allowedNodes(principal);
        if (!store.runExists(runId, allowedNodes)) {
            return null;
        }
        List<InspectFinding> all = store.findings(runId, limit);
        if (principal == null || principal.isGlobal()) {
            return all;
        }
        List<InspectFinding> out = new ArrayList<>();
        for (InspectFinding f : all) {
            Asset a = assets.get(f.assetId());
            if (a != null && visible(a, principal)) {
                out.add(f);
            }
        }
        return out;
    }

    /**
     * 把某资产的当前配置设为该资产类型的期望值（标杆）。
     * 快照与巡检使用同一套关注字段口径，不会把运行态字段带进标杆。
     */
    public Baseline setBaseline(long assetId, AuthPrincipal principal, String actor) {
        Asset a = assets.get(assetId);
        if (a == null || !visible(a, principal)) {
            return null;
        }
        long at = System.currentTimeMillis();
        long snapshotId = store.recordSnapshot(a.id, at, focusFields(a, Set.of()));
        Baseline b = new Baseline(a.typeKey, a.id, a.naturalKey, snapshotId,
                actor == null ? "" : actor, at);
        store.setBaseline(b);
        return b;
    }

    /** 清除该资产所属类型的标杆；本来没有也返回成功（幂等）。 */
    public boolean clearBaseline(long assetId, AuthPrincipal principal) {
        Asset a = assets.get(assetId);
        if (a == null || !visible(a, principal)) {
            return false;
        }
        Baseline current = store.baselineForType(a.typeKey);
        if (current != null && current.assetId() == a.id) {
            store.clearBaseline(a.typeKey);
        }
        return true;
    }

    /** 列出调用者可见的基线。 */
    public List<Baseline> baselines(AuthPrincipal principal) {
        List<Baseline> all = store.baselines();
        if (principal == null || principal.isGlobal()) {
            return all;
        }
        List<Baseline> out = new ArrayList<>();
        for (Baseline b : all) {
            Asset owner = assets.get(b.assetId());
            if (owner != null && visible(owner, principal)) {
                out.add(b);
            }
        }
        return out;
    }

    /** 列出资产快照头（不可见返回 null）。 */
    public List<Snapshot> snapshots(long assetId, int limit, AuthPrincipal principal) {
        Asset a = assets.get(assetId);
        if (a == null || !visible(a, principal)) {
            return null;
        }
        return store.snapshots(assetId, limit);
    }

    /** 资源范围的两个维度：节点分组 + 业务标签；受限用户任一维度不可见即不可见。 */
    boolean visible(Asset asset, AuthPrincipal principal) {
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

    /** 受限用户的可见节点集合；全局用户返回 null 表示不限制。 */
    List<String> allowedNodes(AuthPrincipal principal) {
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

    /** 业务标签维度：台账把标签存在 attrs 的 {@code label.<key>} 上。 */
    static boolean assetAllowed(Asset asset, AuthPrincipal principal) {
        if (principal == null || principal.scope() == null || !principal.scope().limitsAssets()) {
            return true;
        }
        return assetAllowed(asset, principal.scope().effectiveAssetSelectors(), true);
    }

    /** 判断资产是否落在显式节点/标签范围内。 */
    static boolean inScope(Asset asset, List<String> allowedNodes,
                           List<Scope.AssetScope> selectors, boolean limited) {
        if (allowedNodes != null && !allowedNodes.contains(asset.node)) {
            return false;
        }
        return assetAllowed(asset, selectors, limited);
    }

    /** 业务标签维度：优先取管理标签 asset_labels，旧版 label.<key> 属性兜底。 */
    static boolean assetAllowed(Asset asset, List<Scope.AssetScope> selectors, boolean limited) {
        if (!limited) {
            return true;
        }
        if (selectors == null || selectors.isEmpty()) {
            return false;
        }
        for (Scope.AssetScope selector : selectors) {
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

    /** 关注字段三级：显式 fields > 类型模型 focusFields > 全部减运行态字段。 */
    static Set<String> pickFields(List<String> fields) {
        Set<String> pick = new LinkedHashSet<>();
        if (fields != null) {
            for (String f : fields) {
                if (f != null && !f.isBlank()) {
                    pick.add(f.trim());
                }
            }
        }
        return pick;
    }

    /** 判断字段是否纳入比对：显式 fields 优先，否则排除运行态字段。 */
    static boolean includes(Set<String> pick, String key) {
        if (!pick.isEmpty()) {
            return pick.contains(key);
        }
        return !DEFAULT_RUNTIME_FIELDS.contains(key);
    }

    /** 按关注字段口径提取资产属性。 */
    static Map<String, String> focusFields(Asset asset, Set<String> pick) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (asset.attrs == null) {
            return out;
        }
        for (Map.Entry<String, String> e : asset.attrs.entrySet()) {
            if (includes(pick, e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    /** 构造差异项（冗余资产身份信息）。 */
    private static InspectFinding finding(Asset a, long at, String field, String kind,
                                          String level, String expected, String actual,
                                          long baselineAssetId) {
        return InspectFinding.of(a.id, a.typeKey, a.naturalKey, a.name, a.node, at,
                field, kind, level, expected, actual, baselineAssetId);
    }

    /** 值比较口径与资产变更一致：忽略首尾空白与大小写。 */
    private static boolean sameValue(String a, String b) {
        return (a == null ? "" : a.trim()).equalsIgnoreCase(b == null ? "" : b.trim());
    }

    /** 生成巡检范围标签文本（无筛选时受限用户为 scope:mine，否则 all）。 */
    static String scopeLabel(InspectScope scope, List<String> allowedNodes) {
        List<String> parts = new ArrayList<>();
        if (scope != null && scope.type() != null && !scope.type().isBlank()) {
            parts.add("type:" + scope.type().trim());
        }
        if (scope != null && scope.node() != null && !scope.node().isBlank()) {
            parts.add("node:" + scope.node().trim());
        }
        if (scope != null && scope.keyword() != null && !scope.keyword().isBlank()) {
            parts.add("q:" + scope.keyword().trim());
        }
        if (!parts.isEmpty()) {
            return String.join(" ", parts);
        }
        // 受限用户：范围由资源范围决定，说明「我的范围内」比写 all 更诚实。
        return allowedNodes != null ? "scope:mine" : "all";
    }
}
