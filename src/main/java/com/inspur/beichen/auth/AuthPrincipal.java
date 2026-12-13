package com.inspur.beichen.auth;

import java.util.List;

public record AuthPrincipal(String username, String displayName, List<String> roles,
                            List<String> permissions, Scope scope, long tokenVersion) {

    public boolean hasPermission(String permission) {
        if (permissions == null) {
            return false;
        }
        return permissions.contains("*") || permissions.contains(permission);
    }

    public boolean isGlobal() {
        return scope == null || scope.isGlobal();
    }

    public boolean canAccessGroup(String group) {
        return scope == null || scope.containsGroup(group);
    }

    public boolean canAccessNode(String node, String group) {
        return isGlobal() || (group != null && canAccessGroup(group));
    }

    public static AuthPrincipal superAdmin(String username) {
        return new AuthPrincipal(username, username, List.of(PermissionCatalog.ROLE_SUPER_ADMIN),
                List.of("*"), Scope.global(), 0);
    }
}
