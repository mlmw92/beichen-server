package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.inspur.beichen.config.ServerConfig;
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

    /** 用户配置文档命名空间。 */
    private static final String NAMESPACE = "users";
    /** 默认资产范围标签键。 */
    public static final String DEFAULT_SCOPE_LABEL_KEY = "biz";

    /** 用户文档 YAML 序列化器（支持 Java Time，忽略未知字段）。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();
    /** 配置文档持久化器（使用主密钥加密）。 */
    private final ConfigDocumentPersister persister;
    /** 用于初始化首个管理员的认证配置。 */
    private final ServerConfig.Auth seed;
    /** 当前内存中的用户与角色文档。 */
    private UsersDocument doc = new UsersDocument();
    /** 角色名到角色对象的映射（含内置角色）。 */
    private final Map<String, Role> roles = new LinkedHashMap<>();

    /** 加载用户配置文档；不存在或用户列表为空时创建种子管理员。 */
    public AuthStore(ConfigDocumentStore documents, KeyMaterial keys, ServerConfig cfg) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, keys.masterKey(), "yaml");
        this.seed = cfg.auth();
        load();
    }

    /** 按用户名查找用户。 */
    public synchronized Optional<User> findUser(String username) {
        return doc.users.stream().filter(u -> Objects.equals(u.username, username)).findFirst();
    }

    /** 返回用户列表快照。 */
    public synchronized List<User> users() {
        return new ArrayList<>(doc.users);
    }

    /** 返回角色列表快照（含内置角色）。 */
    public synchronized List<Role> roles() {
        return new ArrayList<>(roles.values());
    }

    /** 返回资产范围标签键，未配置时回退为 biz。 */
    public synchronized String scopeLabelKey() {
        return doc.scopeLabelKey == null || doc.scopeLabelKey.isBlank()
                ? DEFAULT_SCOPE_LABEL_KEY : doc.scopeLabelKey;
    }

    /** 修改用户显示名并持久化。 */
    public synchronized void updateDisplayName(String username, String displayName, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        u.displayName = displayName == null ? "" : displayName;
        save(actor);
    }

    /** 按名称查找角色。 */
    public synchronized Optional<Role> role(String name) {
        return Optional.ofNullable(roles.get(name));
    }

    /**
     * 展开用户的有效权限与范围：合并各角色权限点（超级管理员补齐全部权限），
     * 任一角色为全局范围则整体全局，否则汇总分组；资产范围仅在所有角色都限制时生效，
     * 并合并用户自身范围与角色选择器。
     */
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

    /** 校验用户名与密码，通过后返回展开后的主体；用户不存在、禁用或密码错误返回空。 */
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

    /** 更新最近登录时间与 IP 并持久化。 */
    public synchronized void touchLogin(String username, String ip) {
        findUser(username).ifPresent(u -> {
            u.lastLoginAt = Instant.now();
            u.lastLoginIp = ip == null ? "" : ip;
            save(username);
        });
    }

    /** 创建用户：校验用户名唯一、至少一个角色、密码强度，保存 SM3 哈希并持久化。 */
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

    /** 更新用户显示名、角色与范围（仅更新非 null 字段）；空角色列表忽略。 */
    public synchronized void updateUser(String username, User patch, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (patch.displayName != null) u.displayName = patch.displayName;
        if (patch.roles != null && !patch.roles.isEmpty()) u.roles = new ArrayList<>(patch.roles);
        if (patch.scope != null) u.scope = patch.scope;
        save(actor);
    }

    /** 重置密码并递增 tokenVersion 使旧令牌立即失效。 */
    public synchronized void resetPassword(String username, String password, String actor) {
        validatePassword(password);
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        u.passwordHash = Sm3Password.hash(password);
        u.tokenVersion++;
        save(actor);
    }

    /** 启用/禁用用户并递增 tokenVersion；禁止禁用最后一个启用的超级管理员。 */
    public synchronized void setStatus(String username, String status, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (User.DISABLED.equals(status) && isLastSuperAdmin(username)) {
            throw new IllegalStateException("不能禁用最后一个启用的超级管理员");
        }
        u.status = status;
        u.tokenVersion++;
        save(actor);
    }

    /** 删除用户；禁止删除最后一个超级管理员。 */
    public synchronized void deleteUser(String username, String actor) {
        User u = findUser(username).orElseThrow(() -> new IllegalArgumentException("用户不存在: " + username));
        if (isLastSuperAdmin(username)) {
            throw new IllegalStateException("不能删除最后一个超级管理员");
        }
        doc.users.remove(u);
        save(actor);
    }

    /** 创建自定义角色（校验名称唯一与范围合法性）并持久化。 */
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

    /** 更新自定义角色；内置角色不可修改，仅更新非 null 字段。 */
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

    /** 删除自定义角色；内置角色或仍有用户绑定的角色不可删除。 */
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

    /** 校验角色范围模式取值与资产范围标签键是否为约定键。 */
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

    /** 判断目标用户是否为最后一个启用中的超级管理员。 */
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

    /** 加载内置角色与持久化文档；文档缺失或没有用户时创建种子管理员。 */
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

    /** 创建初始超级管理员（用户名/密码取认证配置，缺省 admin/admin）并保存。 */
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

    /** 把自定义角色与用户写入配置文档（内置角色不落盘）。 */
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

    /** 校验用户名格式：3-32 位字母、数字、下划线、点或连字符。 */
    private static void validateUsername(String username) {
        if (username == null || !username.matches("^[a-zA-Z0-9_.-]{3,32}$")) {
            throw new IllegalArgumentException("用户名仅允许字母、数字、下划线、点、连字符，长度 3-32");
        }
    }

    /** 校验密码强度：至少 8 位，且包含大小写字母、数字、特殊字符中的至少两类。 */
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
