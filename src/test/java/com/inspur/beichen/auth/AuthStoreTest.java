package com.inspur.beichen.auth;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.configdoc.KeyMaterial;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AuthStoreTest {

    @Test
    void seedsSuperAdminAndExpandsPermissions() {
        AuthStore store = newStore();

        User admin = store.findUser("admin").orElseThrow();
        assertEquals(User.ENABLED, admin.status);
        AuthPrincipal p = store.expand(admin);
        assertTrue(p.isGlobal());
        assertTrue(p.hasPermission("users:manage"));
        assertTrue(p.hasPermission("ops:exec"));
        assertEquals(AuthStore.DEFAULT_SCOPE_LABEL_KEY, store.scopeLabelKey());
    }

    @Test
    void createsRestrictedUserAndPersistsAcrossReload() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        KeyMaterial keys = new KeyMaterial(config());
        AuthStore store = new AuthStore(docs, keys, config());
        User u = new User();
        u.username = "alice";
        u.displayName = "Alice";
        u.roles = new java.util.ArrayList<>(List.of(PermissionCatalog.ROLE_READ_ONLY));
        u.scope = Scope.restricted(List.of("g1"));
        store.createUser(u, "Abcdef12!", "admin");

        AuthPrincipal p = store.verifyPassword("alice", "Abcdef12!").orElseThrow();
        assertFalse(p.isGlobal());
        assertTrue(p.canAccessGroup("g1"));
        assertFalse(p.canAccessGroup("g2"));
        assertTrue(p.hasPermission("nodes:read"));
        assertFalse(p.hasPermission("nodes:write"));

        AuthStore reloaded = new AuthStore(docs, keys, config());
        User again = reloaded.findUser("alice").orElseThrow();
        assertEquals("Alice", again.displayName);
        assertNotNull(again.createdAt);
        assertTrue(reloaded.verifyPassword("alice", "Abcdef12!").isPresent());
    }

    @Test
    void resetPasswordBumpsTokenVersion() {
        AuthStore store = newStore();
        User before = store.findUser("admin").orElseThrow();
        long version = before.tokenVersion;

        store.resetPassword("admin", "NewPass12!", "admin");

        User after = store.findUser("admin").orElseThrow();
        assertEquals(version + 1, after.tokenVersion);
        assertTrue(store.verifyPassword("admin", "NewPass12!").isPresent());
        assertFalse(store.verifyPassword("admin", "admin").isPresent());
    }

    @Test
    void protectsLastEnabledSuperAdmin() {
        AuthStore store = newStore();

        assertThrows(IllegalStateException.class,
                () -> store.setStatus("admin", User.DISABLED, "admin"));
        assertThrows(IllegalStateException.class,
                () -> store.deleteUser("admin", "admin"));
    }

    @Test
    void roleAssetScopeMustUseConfiguredLabelKey() {
        AuthStore store = newStore();
        Role bad = new Role();
        bad.name = "bad";
        bad.permissions = List.of("assets:read");
        bad.scopeMode = Scope.RESTRICTED;
        bad.scopeGroups = List.of("g1");
        bad.assetMode = Scope.ASSET_LIMITED;
        bad.assetLabels = List.of(new Scope.AssetScope("env", "prod"));

        assertThrows(IllegalArgumentException.class, () -> store.createRole(bad, "admin"));

        Role good = new Role();
        good.name = "good";
        good.permissions = List.of("assets:read");
        good.scopeMode = Scope.RESTRICTED;
        good.scopeGroups = List.of("g1");
        good.assetMode = Scope.ASSET_LIMITED;
        good.assetLabels = List.of(new Scope.AssetScope("biz", "pay"));
        store.createRole(good, "admin");

        assertTrue(store.role("good").isPresent());
    }

    @Test
    void readsGoStyleYamlWithTimestampsAndScope() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore docs = new ConfigDocumentStore(jdbc);
        ConfigDocumentPersister persister = new ConfigDocumentPersister(docs, "users", null, "yaml");
        String yaml = """
                users:
                  - username: admin
                    display_name: 管理员
                    password_hash: admin
                    roles: [超级管理员]
                    scope:
                      mode: global
                      groups: []
                    status: enabled
                    token_version: 3
                    created_by: system
                    created_at: 2026-01-02T03:04:05Z
                    last_login_at: 2026-01-03T04:05:06Z
                    last_login_ip: 10.0.0.1
                roles: []
                """;
        persister.save(yaml.getBytes(StandardCharsets.UTF_8), "go");

        AuthStore store = new AuthStore(docs, new KeyMaterial(config()), config());

        User u = store.findUser("admin").orElseThrow();
        assertEquals("管理员", u.displayName);
        assertEquals(3, u.tokenVersion);
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), u.createdAt);
        assertEquals(Instant.parse("2026-01-03T04:05:06Z"), u.lastLoginAt);
        assertEquals("10.0.0.1", u.lastLoginIp);
    }

    private static AuthStore newStore() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        return new AuthStore(new ConfigDocumentStore(jdbc), new KeyMaterial(config()), config());
    }

    private static LegacyConfig config() {
        return new LegacyConfig(":18080",
                new LegacyConfig.Tsdb("victoriametrics", "http://127.0.0.1:8428", "http://127.0.0.1:8428",
                        "/api/v1/write", "/api/v1/query", "/api/v1/query_range", 10, 30),
                new LegacyConfig.Database("mysql", "jdbc:h2:mem:x", 2, 1, 1800, ""),
                new LegacyConfig.Auth(true, "admin", "admin", "secret"),
                new LegacyConfig.AgentAuth(false, ""));
    }
}
