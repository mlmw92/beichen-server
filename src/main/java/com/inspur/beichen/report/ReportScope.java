package com.inspur.beichen.report;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.AuthService;
import com.inspur.beichen.auth.AuthStore;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.auth.User;
import com.inspur.beichen.inspect.ScopeLabel;
import com.inspur.beichen.inspect.ScopeSnapshot;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 身份 → 报告范围与权限跳过（请求路径与调度路径共用同一实现）。 */
public final class ReportScope {

    /** 工具类，禁止实例化。 */
    private ReportScope() {
    }

    /**
     * 按登录身份折算报告范围与因缺少权限而跳过的章节。
     *
     * @param p     登录身份，null 表示不限范围
     * @param nodes 节点注册表，用于按分组过滤可见节点
     * @return 生效范围与跳过章节说明
     */
    public static ScopeResolution forPrincipal(AuthPrincipal p, NodeRegistry nodes) {
        if (p == null) {
            return ScopeResolution.all();
        }
        ScopeSnapshot scope = new ScopeSnapshot();
        scope.nodeMode = ScopeSnapshot.MODE_ALL;
        scope.nodes = null;
        scope.assetMode = ScopeSnapshot.MODE_ALL;
        scope.labels = null;
        if (!p.isGlobal()) {
            scope.nodeMode = ScopeSnapshot.MODE_LIMITED;
            List<String> allowed = new ArrayList<>();
            if (nodes != null) {
                for (Node n : nodes.listHostNodes()) {
                    if (p.canAccessGroup(n.group)) {
                        allowed.add(n.hostname);
                    }
                }
            }
            scope.nodes = allowed;
        }
        Scope ps = p.scope();
        if (ps != null && ps.limitsAssets()) {
            scope.assetMode = ScopeSnapshot.MODE_LIMITED;
            List<ScopeLabel> labels = new ArrayList<>();
            for (Scope.AssetScope sel : ps.effectiveAssetSelectors()) {
                labels.add(new ScopeLabel(sel.key, sel.value));
            }
            scope.labels = labels;
        }
        scope.normalize();

        Map<String, String> skipped = new LinkedHashMap<>();
        for (String id : List.of(ReportSections.ASSETS, ReportSections.CONTAINER, ReportSections.LOGS)) {
            String perm = ReportSections.permission(id);
            if (!perm.isEmpty() && !p.hasPermission(perm)) {
                skipped.put(id, "缺少 " + perm + " 权限");
            }
        }
        return new ScopeResolution(scope, skipped);
    }

    /**
     * 按用户名折算调度执行范围：未启用认证时一律不限；启用认证但解析不到或已停用返回 empty（fail-closed）。
     */
    public static Optional<ScopeResolution> resolveUser(String username, AuthService auth,
                                                        AuthStore users, NodeRegistry nodes) {
        if (auth == null || !auth.enabled()) {
            return Optional.of(ScopeResolution.all());
        }
        if (users == null) {
            return Optional.empty();
        }
        String name = username == null ? "" : username.trim();
        Optional<User> user = users.findUser(name);
        if (user.isEmpty() || !user.get().enabled()) {
            return Optional.empty();
        }
        AuthPrincipal principal = users.expand(user.get());
        return Optional.of(forPrincipal(principal, nodes));
    }
}
