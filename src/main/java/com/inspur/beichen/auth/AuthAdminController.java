package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 用户、角色与权限目录管理接口（需对应管理权限）。 */
@RestController
public class AuthAdminController {

    /** 认证服务。 */
    private final AuthService auth;
    /** 用户与角色存储。 */
    private final AuthStore users;

    /** 注入认证服务与用户存储。 */
    public AuthAdminController(AuthService auth, AuthStore users) {
        this.auth = auth;
        this.users = users;
    }

    /** 查询登录认证是否启用（公开接口，前端据此决定是否显示登录页）。 */
    @GetMapping("/api/v1/auth-info")
    public Map<String, Object> authInfo() {
        return Map.of("authEnabled", auth.enabled());
    }

    @PostMapping("/api/v1/auth/change-password")
    /** 当前登录用户修改自己的密码：先校验原密码，失败返回 401。 */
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

    /** 列出全部用户（脱敏视图，不含密码哈希）。 */
    @GetMapping("/api/v1/users")
    @RequirePermission("users:manage")
    public Map<String, Object> listUsers() {
        return Map.of("users", users.users().stream().map(UserView::of).toList());
    }

    /** 创建用户；未提供范围时默认全局，未提供角色时为空列表。 */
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

    /** 查询单个用户，不存在返回 404。 */
    @GetMapping("/api/v1/users/{username}")
    @RequirePermission("users:manage")
    public ResponseEntity<?> getUser(@PathVariable String username) {
        return users.findUser(username)
                .<ResponseEntity<?>>map(u -> ResponseEntity.ok(UserView.of(u)))
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "用户不存在")));
    }

    /** 更新用户显示名、角色或数据范围；仅更新请求中非 null 的字段。 */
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
    /** 管理员重置指定用户密码并使其旧令牌失效；新密码不能为空。 */
    public ResponseEntity<?> resetPassword(@PathVariable String username, @RequestBody PasswordRequest req,
                                           @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        if (req.newPassword() == null || req.newPassword().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "新密码不能为空"));
        }
        users.resetPassword(username, req.newPassword(), principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 禁用用户并递增 tokenVersion 使已签发令牌失效；禁止禁用最后一个超级管理员。 */
    @PostMapping("/api/v1/users/{username}/disable")
    @RequirePermission("users:manage")
    public ResponseEntity<?> disable(@PathVariable String username,
                                     @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.setStatus(username, User.DISABLED, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 启用用户。 */
    @PostMapping("/api/v1/users/{username}/enable")
    @RequirePermission("users:manage")
    public ResponseEntity<?> enable(@PathVariable String username,
                                    @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.setStatus(username, User.ENABLED, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 删除用户；禁止删除最后一个超级管理员。 */
    @DeleteMapping("/api/v1/users/{username}")
    @RequirePermission("users:manage")
    public ResponseEntity<?> delete(@PathVariable String username,
                                    @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.deleteUser(username, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 列出全部内置与自定义角色。 */
    @GetMapping("/api/v1/roles")
    @RequirePermission("roles:read")
    public Map<String, Object> listRoles() {
        return Map.of("roles", users.roles());
    }

    /** 创建自定义角色并校验权限点均存在于权限目录。 */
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

    /** 查询单个角色，不存在返回 404。 */
    @GetMapping("/api/v1/roles/{name}")
    @RequirePermission("roles:read")
    public ResponseEntity<?> getRole(@PathVariable String name) {
        return users.role(name)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "角色不存在")));
    }

    /** 更新自定义角色；内置角色不可修改。 */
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

    /** 删除未被任何用户绑定的自定义角色；内置角色不可删除。 */
    @DeleteMapping("/api/v1/roles/{name}")
    @RequirePermission("roles:manage")
    public ResponseEntity<?> deleteRole(@PathVariable String name,
                                        @RequestAttribute(AuthFilter.PRINCIPAL_ATTR) AuthPrincipal principal) {
        users.deleteRole(name, principal.username());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 返回按业务域分组的权限目录与资产范围标签键，供角色编辑页展示。 */
    @GetMapping("/api/v1/permissions/catalog")
    @RequirePermission("roles:read")
    public Map<String, Object> permissionCatalog() {
        return Map.of(
                "domains", PermissionCatalog.catalog(),
                "assetScopeLabelKey", users.scopeLabelKey());
    }

    /** 校验角色权限点均在权限目录内，未知权限点直接拒绝。 */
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

    /** 创建用户请求体；兼容 snake_case 的 display_name。 */
    public record CreateUserRequest(String username,
                                    @com.fasterxml.jackson.annotation.JsonAlias("display_name") String displayName,
                                    String password, List<String> roles, Scope scope) {
    }

    /** 更新用户请求体；仅非 null 字段生效。 */
    public record UpdateUserRequest(@com.fasterxml.jackson.annotation.JsonAlias("display_name") String displayName,
                                    List<String> roles, Scope scope) {
    }

    /** 管理员重置密码请求体。 */
    public record PasswordRequest(@com.fasterxml.jackson.annotation.JsonAlias("password") String newPassword) {
    }

    /** 用户自助修改密码请求体（旧密码 + 新密码）。 */
    public record PasswordChange(@com.fasterxml.jackson.annotation.JsonAlias("old_password") String oldPassword,
                                 @com.fasterxml.jackson.annotation.JsonAlias("new_password") String newPassword) {
    }

    /** 创建/更新角色请求体，兼容 snake_case 字段名。 */
    public record RoleRequest(String name, String description, List<String> permissions,
                              @com.fasterxml.jackson.annotation.JsonAlias("scope_mode") String scopeMode,
                              @com.fasterxml.jackson.annotation.JsonAlias("scope_groups") List<String> scopeGroups,
                              @com.fasterxml.jackson.annotation.JsonAlias("asset_mode") String assetMode,
                              @com.fasterxml.jackson.annotation.JsonAlias("asset_labels") List<Scope.AssetScope> assetLabels) {
    }
}
