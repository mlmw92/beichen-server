package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class AuthAdminController {

    private final AuthService auth;
    private final AuthStore users;

    public AuthAdminController(AuthService auth, AuthStore users) {
        this.auth = auth;
        this.users = users;
    }

    @GetMapping("/api/v1/auth-info")
    public Map<String, Object> authInfo() {
        return Map.of("authEnabled", auth.enabled());
    }

    @PostMapping("/api/v1/auth/change-password")
    public ResponseEntity<?> changePassword(@RequestBody PasswordChange req,
                                            @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        if (!auth.enabled()) {
            return ResponseEntity.badRequest().body(Map.of("error", "登录认证未启用"));
        }
        if (!users.verifyPassword(principal.username(), req.oldPassword()).isPresent()) {
            return ResponseEntity.status(401).body(Map.of("error", "原密码错误"));
        }
        users.resetPassword(principal.username(), req.newPassword(), principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/api/v1/users")
    @RequirePermission("users:manage")
    public Map<String, Object> listUsers() {
        return Map.of("users", users.users().stream().map(UserView::of).toList());
    }

    @PostMapping("/api/v1/users")
    @RequirePermission("users:manage")
    public ResponseEntity<?> createUser(@RequestBody CreateUserRequest req,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        User u = new User();
        u.username = req.username();
        u.displayName = req.displayName();
        u.roles = req.roles() == null ? new ArrayList<>() : new ArrayList<>(req.roles());
        u.scope = req.scope() == null ? Scope.global() : req.scope();
        u.status = User.ENABLED;
        users.createUser(u, req.password(), principal.username());
        return ResponseEntity.ok(UserView.of(u));
    }

    @GetMapping("/api/v1/users/{username}")
    @RequirePermission("users:manage")
    public ResponseEntity<?> getUser(@PathVariable String username) {
        return users.findUser(username)
                .<ResponseEntity<?>>map(u -> ResponseEntity.ok(UserView.of(u)))
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "用户不存在")));
    }

    @PutMapping("/api/v1/users/{username}")
    @RequirePermission("users:manage")
    public ResponseEntity<?> updateUser(@PathVariable String username, @RequestBody UpdateUserRequest req,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        User patch = new User();
        patch.displayName = req.displayName();
        patch.roles = req.roles();
        patch.scope = req.scope();
        users.updateUser(username, patch, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/v1/users/{username}/reset-password")
    @RequirePermission("users:manage")
    public ResponseEntity<?> resetPassword(@PathVariable String username, @RequestBody PasswordRequest req,
                                           @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        if (req.newPassword() == null || req.newPassword().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "新密码不能为空"));
        }
        users.resetPassword(username, req.newPassword(), principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/v1/users/{username}/disable")
    @RequirePermission("users:manage")
    public ResponseEntity<?> disable(@PathVariable String username,
                                     @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.setStatus(username, User.DISABLED, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/v1/users/{username}/enable")
    @RequirePermission("users:manage")
    public ResponseEntity<?> enable(@PathVariable String username,
                                    @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.setStatus(username, User.ENABLED, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @DeleteMapping("/api/v1/users/{username}")
    @RequirePermission("users:manage")
    public ResponseEntity<?> delete(@PathVariable String username,
                                    @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.deleteUser(username, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/api/v1/roles")
    @RequirePermission("roles:read")
    public Map<String, Object> listRoles() {
        return Map.of("roles", users.roles());
    }

    @PostMapping("/api/v1/roles")
    @RequirePermission("roles:manage")
    public ResponseEntity<?> createRole(@RequestBody RoleRequest req,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        Role role = new Role();
        role.name = req.name();
        role.description = req.description() == null ? "" : req.description();
        role.permissions = req.permissions() == null ? new ArrayList<>() : new ArrayList<>(req.permissions());
        role.scopeMode = req.scopeMode();
        role.scopeGroups = req.scopeGroups() == null ? new ArrayList<>() : new ArrayList<>(req.scopeGroups());
        role.assetMode = req.assetMode();
        role.assetLabels = req.assetLabels() == null ? new ArrayList<>() : new ArrayList<>(req.assetLabels());
        validateRolePermissions(role);
        users.createRole(role, principal.username());
        return ResponseEntity.ok(role);
    }

    @GetMapping("/api/v1/roles/{name}")
    @RequirePermission("roles:read")
    public ResponseEntity<?> getRole(@PathVariable String name) {
        return users.role(name)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "角色不存在")));
    }

    @PutMapping("/api/v1/roles/{name}")
    @RequirePermission("roles:manage")
    public ResponseEntity<?> updateRole(@PathVariable String name, @RequestBody RoleRequest req,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        Role patch = new Role();
        patch.description = req.description();
        patch.permissions = req.permissions();
        patch.scopeMode = req.scopeMode();
        patch.scopeGroups = req.scopeGroups();
        patch.assetMode = req.assetMode();
        patch.assetLabels = req.assetLabels();
        validateRolePermissions(patch);
        users.updateRole(name, patch, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @DeleteMapping("/api/v1/roles/{name}")
    @RequirePermission("roles:manage")
    public ResponseEntity<?> deleteRole(@PathVariable String name,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.deleteRole(name, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/api/v1/permissions/catalog")
    @RequirePermission("roles:read")
    public Map<String, Object> permissionCatalog() {
        return Map.of(
                "domains", PermissionCatalog.catalog(),
                "assetScopeLabelKey", users.scopeLabelKey());
    }

    private static void validateRolePermissions(Role role) {
        Set<String> all = new HashSet<>(PermissionCatalog.allKeys());
        if (role.permissions != null) {
            for (String p : role.permissions) {
                if (!all.contains(p)) {
                    throw new IllegalArgumentException("未知权限点: " + p);
                }
            }
        }
    }

    public record CreateUserRequest(String username,
                                    @com.fasterxml.jackson.annotation.JsonAlias("display_name") String displayName,
                                    String password, List<String> roles, Scope scope) {
    }

    public record UpdateUserRequest(@com.fasterxml.jackson.annotation.JsonAlias("display_name") String displayName,
                                    List<String> roles, Scope scope) {
    }

    public record PasswordRequest(@com.fasterxml.jackson.annotation.JsonAlias("password") String newPassword) {
    }

    public record PasswordChange(@com.fasterxml.jackson.annotation.JsonAlias("old_password") String oldPassword,
                                 @com.fasterxml.jackson.annotation.JsonAlias("new_password") String newPassword) {
    }

    public record RoleRequest(String name, String description, List<String> permissions,
                              @com.fasterxml.jackson.annotation.JsonAlias("scope_mode") String scopeMode,
                              @com.fasterxml.jackson.annotation.JsonAlias("scope_groups") List<String> scopeGroups,
                              @com.fasterxml.jackson.annotation.JsonAlias("asset_mode") String assetMode,
                              @com.fasterxml.jackson.annotation.JsonAlias("asset_labels") List<Scope.AssetScope> assetLabels) {
    }
}
