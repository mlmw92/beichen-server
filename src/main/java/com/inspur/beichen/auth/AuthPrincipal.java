package com.inspur.beichen.auth;

import java.util.List;

/**
 * 已认证主体：用户身份、角色、展开后的权限点、数据范围与令牌版本。
 *
 * @param username     用户名
 * @param displayName  显示名
 * @param roles        角色名列表
 * @param permissions  权限点集合；包含 "*" 表示全部权限
 * @param scope        节点分组与资产数据范围
 * @param tokenVersion 令牌版本，用于改密/禁用后使旧令牌失效
 */
public record AuthPrincipal(String username, String displayName, List<String> roles,
                            List<String> permissions, Scope scope, long tokenVersion) {

    /** 判断是否拥有指定权限点；"*" 通配全部权限。 */
    public boolean hasPermission(String permission) {
        if (permissions == null) {
            return false;
        }
        return permissions.contains("*") || permissions.contains(permission);
    }

    /** 是否拥有全局范围（未设置范围视为全局）。 */
    public boolean isGlobal() {
        return scope == null || scope.isGlobal();
    }

    /** 判断是否可访问指定节点分组。 */
    public boolean canAccessGroup(String group) {
        return scope == null || scope.containsGroup(group);
    }

    /** 判断是否可访问节点：全局范围直接允许，否则节点必须属于可访问分组。 */
    public boolean canAccessNode(String node, String group) {
        return isGlobal() || (group != null && canAccessGroup(group));
    }

    /** 构造拥有全部权限与全局范围的超级管理员主体。 */
    public static AuthPrincipal superAdmin(String username) {
        return new AuthPrincipal(username, username, List.of(PermissionCatalog.ROLE_SUPER_ADMIN),
                List.of("*"), Scope.global(), 0);
    }
}
