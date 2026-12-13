package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.configdoc.KeyMaterial;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * 多用户与角色的内存缓存 + 配置文档持久化（namespace=users，YAML）。
 * 内置角色始终注入；自定义角色从文档加载。
 */
@Component
public class AuthStore {

    private static final String NAMESPACE = "users";
    public static final String DEFAULT_SCOPE_LABEL_KEY = "biz";

    private final YAMLMapper yaml = YAMLMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();
    private final ConfigDocumentPersister persister;
    private final LegacyConfig.Auth seed;
    private UsersDocument doc = new UsersDocument();
    private final Map<String, Role> roles = new LinkedHashMap<>();

    public AuthStore(ConfigDocumentStore documents, KeyMaterial keys, LegacyConfig cfg) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, keys.masterKey(), "yaml");
        this.seed = cfg.auth();
        load();
    }

    public synchronized Optional<User> findUser(String username) {
        return doc.users.stream().filter(u -> Objects.equals(u.username, username)).findFirst();
    }

    public synchronized List<User> users() {
        return new ArrayList<>(doc.users);
    }

    public synchronized List<Role> roles() {
        return new ArrayList<>(roles.values());
    }

    public synchronized String scopeLabelKey() {
        return doc.scopeLabelKey == null || doc.scopeLabelKey.isBlank()
                ? DEFAULT_SCOPE_LABEL_KEY : doc.scopeLabelKey;
    }

    public synchronized void updateDisplayName(String username, String displayName, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        u.displayName = displayName == null ? "" : displayName;
        save(actor);
    }

    public synchronized Optional<Role> role(String name) {
        return Optional.ofNullable(roles.get(name));
    }

    public synchronized AuthPrincipal expand(User user) {
        if (user == null) {
            return null;
        }
        Set<String> perms = new LinkedHashSet<>();
        boolean scopeGlobal = false;
        Set<String> groups = new LinkedHashSet<>();
        boolean roleUnlimitedAssets = false;
        boolean roleLimitedAssets = false;
        Map<String, Scope.AssetScope> assetSelectors = new LinkedHashMap<>();

        for (String roleName : user.roles) {
            Role role = roles.get(roleName);
            if (role == null) {
                continue;
            }
            perms.addAll(role.permissions);
            if (PermissionCatalog.ROLE_SUPER_ADMIN.equals(role.name)) {
                perms.addAll(PermissionCatalog.allKeys());
            }
            Scope rs = role.roleScope();
            if (rs.isGlobal()) {
                scopeGlobal = true;
            } else {
                groups.addAll(rs.groups);
            }
            if (!rs.limitsAssets()) {
                roleUnlimitedAssets = true;
            } else {
                roleLimitedAssets = true;
                for (Scope.AssetScope s : rs.effectiveAssetSelectors()) {
                    assetSelectors.put(s.key + "\u0000" + s.value, s);
                }
            }
        }

        if (!scopeGlobal) {
            Scope us = user.scope == null ? Scope.global() : user.scope;
            if (!us.isGlobal()) {
                groups.addAll(us.groups);
            }
        }

        Scope scope = new Scope();
        if (scopeGlobal) {
            scope.mode = Scope.GLOBAL;
        } else {
            scope.mode = Scope.RESTRICTED;
            scope.groups = new ArrayList<>(groups);
        }

        boolean userLimited = user.scope != null && user.scope.limitsAssets();
        if (userLimited) {
            for (Scope.AssetScope s : user.scope.effectiveAssetSelectors()) {
                assetSelectors.put(s.key + "\u0000" + s.value, s);
            }
        }
        boolean assetOn = userLimited || (roleLimitedAssets && !roleUnlimitedAssets);
        if (assetOn) {
            scope.assetMode = Scope.ASSET_LIMITED;
            scope.assetLabels = new ArrayList<>(assetSelectors.values());
        } else {
            scope.assetMode = Scope.ASSET_ALL;
        }

        return new AuthPrincipal(user.username,
                user.displayName == null || user.displayName.isBlank() ? user.username : user.displayName,
                new ArrayList<>(user.roles), new ArrayList<>(perms), scope, user.tokenVersion);
    }

    public synchronized Optional<AuthPrincipal> verifyPassword(String username, String password) {
        Optional<User> u = findUser(username);
        if (u.isEmpty() || !u.get().enabled()) {
            return Optional.empty();
        }
        if (!Sm3Password.verify(u.get().passwordHash, password)) {
            return Optional.empty();
        }
        return Optional.of(expand(u.get()));
    }

    public synchronized void touchLogin(String username, String ip) {
        findUser(username).ifPresent(u -> {
            u.lastLoginAt = Instant.now();
            u.lastLoginIp = ip == null ? "" : ip;
            save(username);
        });
    }

    public synchronized void createUser(User user, String password, String actor) {
        if (findUser(user.username).isPresent()) {
            throw new IllegalArgumentException("用户已存在: " + user.username);
        }
        validateUsername(user.username);
        if (user.roles == null || user.roles.isEmpty()) {
            throw new IllegalArgumentException("用户至少需绑定一个角色");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("密码不能为空");
        }
        validatePassword(password);
        user.passwordHash = Sm3Password.hash(password);
        user.status = user.status == null || user.status.isBlank() ? User.ENABLED : user.status;
        user.createdBy = actor;
        user.createdAt = Instant.now();
        user.tokenVersion = 0;
        doc.users.add(user);
        save(actor);
    }

    public synchronized void updateUser(String username, User patch, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (patch.displayName != null) u.displayName = patch.displayName;
        if (patch.roles != null && !patch.roles.isEmpty()) u.roles = new ArrayList<>(patch.roles);
        if (patch.scope != null) u.scope = patch.scope;
        save(actor);
    }

    public synchronized void resetPassword(String username, String password, String actor) {
        validatePassword(password);
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        u.passwordHash = Sm3Password.hash(password);
        u.tokenVersion++;
        save(actor);
    }

    public synchronized void setStatus(String username, String status, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (User.DISABLED.equals(status) && isLastSuperAdmin(username)) {
            throw new IllegalStateException("不能禁用最后一个启用的超级管理员");
        }
        u.status = status;
        u.tokenVersion++;
        save(actor);
    }

    public synchronized void deleteUser(String username, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (isLastSuperAdmin(username)) {
            throw new IllegalStateException("不能删除最后一个超级管理员");
        }
        doc.users.remove(u);
        save(actor);
    }

    public synchronized void createRole(Role role, String actor) {
        if (role.name == null || role.name.isBlank()) {
            throw new IllegalArgumentException("角色名不能为空");
        }
        if (roles.containsKey(role.name)) {
            throw new IllegalArgumentException("角色已存在: " + role.name);
        }
        validateRoleScope(role);
        role.builtin = false;
        role.createdBy = actor;
        roles.put(role.name, role);
        save(actor);
    }

    public synchronized void updateRole(String name, Role patch, String actor) {
        Role existing = roles.get(name);
        if (existing == null) {
            throw new IllegalArgumentException("角色不存在: " + name);
        }
        if (existing.builtin) {
            throw new IllegalStateException("内置角色不可修改");
        }
        validateRoleScope(patch);
        if (patch.description != null) existing.description = patch.description;
        if (patch.permissions != null) existing.permissions = new ArrayList<>(patch.permissions);
        if (patch.scopeMode != null) existing.scopeMode = patch.scopeMode;
        if (patch.scopeGroups != null) existing.scopeGroups = new ArrayList<>(patch.scopeGroups);
        if (patch.assetMode != null) existing.assetMode = patch.assetMode;
        if (patch.assetLabels != null) existing.assetLabels = new ArrayList<>(patch.assetLabels);
        save(actor);
    }

    public synchronized void deleteRole(String name, String actor) {
        Role r = roles.get(name);
        if (r == null) {
            throw new IllegalArgumentException("角色不存在: " + name);
        }
        if (r.builtin) {
            throw new IllegalStateException("内置角色不可删除");
        }
        for (User u : doc.users) {
            if (u.roles.contains(name)) {
                throw new IllegalStateException("仍有用户绑定该角色: " + u.username);
            }
        }
        roles.remove(name);
        save(actor);
    }

    private void validateRoleScope(Role role) {
        if (role.scopeMode != null && !Scope.GLOBAL.equals(role.scopeMode)
                && !Scope.RESTRICTED.equals(role.scopeMode)) {
            throw new IllegalArgumentException("scope_mode 只能是 global 或 restricted");
        }
        if (role.assetMode != null && !Scope.ASSET_ALL.equals(role.assetMode)
                && !Scope.ASSET_LIMITED.equals(role.assetMode)) {
            throw new IllegalArgumentException("asset_mode 只能是 all 或 limited");
        }
        String allowed = scopeLabelKey();
        if (role.assetLabels != null) {
            for (Scope.AssetScope s : role.assetLabels) {
                if (s != null && s.key != null && !s.key.equals(allowed)) {
                    throw new IllegalArgumentException("业务范围标签键必须是约定键 " + allowed);
                }
            }
        }
    }

    private boolean isLastSuperAdmin(String username) {
        User target = findUser(username).orElse(null);
        if (target == null || !target.roles.contains(PermissionCatalog.ROLE_SUPER_ADMIN) || !target.enabled()) {
            return false;
        }
        long count = doc.users.stream()
                .filter(u -> u.enabled() && u.roles.contains(PermissionCatalog.ROLE_SUPER_ADMIN))
                .count();
        return count <= 1;
    }

    private void load() {
        for (Role r : PermissionCatalog.builtinRoles()) {
            roles.put(r.name, r);
        }
        byte[] data = persister.load();
        if (data != null) {
            try {
                UsersDocument loaded = yaml.readValue(data, UsersDocument.class);
                if (loaded != null) {
                    doc = loaded;
                    if (doc.users == null) doc.users = new ArrayList<>();
                    if (doc.roles == null) doc.roles = new ArrayList<>();
                }
            } catch (Exception e) {
                throw new IllegalStateException("解析用户配置文档失败", e);
            }
        } else {
            seed();
        }
        if (doc.users.isEmpty()) {
            seed();
        }
        for (Role r : doc.roles) {
            if (!roles.containsKey(r.name)) {
                roles.put(r.name, r);
            }
        }
    }

    private void seed() {
        User admin = new User();
        admin.username = seed.username() == null || seed.username().isBlank() ? "admin" : seed.username();
        admin.displayName = admin.username;
        admin.passwordHash = seed.password() == null || seed.password().isBlank() ? "admin" : seed.password();
        admin.roles = new ArrayList<>(List.of(PermissionCatalog.ROLE_SUPER_ADMIN));
        admin.scope = Scope.global();
        admin.status = User.ENABLED;
        admin.createdBy = "system";
        admin.createdAt = Instant.now();
        doc.users.add(admin);
        save("system");
    }

    private synchronized void save(String actor) {
        doc.roles = new ArrayList<>();
        for (Role r : roles.values()) {
            if (!r.builtin) {
                doc.roles.add(r);
            }
        }
        try {
            byte[] data = yaml.writeValueAsBytes(doc);
            persister.save(data, actor);
        } catch (Exception e) {
            throw new IllegalStateException("保存用户配置文档失败", e);
        }
    }

    private static void validateUsername(String username) {
        if (username == null || !username.matches("^[a-zA-Z0-9_.-]{3,32}$")) {
            throw new IllegalArgumentException("用户名仅允许字母、数字、下划线、点、连字符，长度 3-32");
        }
    }

    public static void validatePassword(String password) {
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("密码至少 8 位");
        }
        boolean lower = false, upper = false, digit = false, special = false;
        for (char c : password.toCharArray()) {
            if (c >= 'a' && c <= 'z') lower = true;
            else if (c >= 'A' && c <= 'Z') upper = true;
            else if (c >= '0' && c <= '9') digit = true;
            else special = true;
        }
        int classes = (lower ? 1 : 0) + (upper ? 1 : 0) + (digit ? 1 : 0) + (special ? 1 : 0);
        if (classes < 2) {
            throw new IllegalArgumentException("密码需至少包含大小写字母、数字、特殊字符中的两类");
        }
    }
}
