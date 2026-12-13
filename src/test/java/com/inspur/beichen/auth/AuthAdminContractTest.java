package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AuthAdminContractTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void catalogUsesChineseDomainsAndUniqueKeys() {
        List<PermissionCatalog.Domain> domains = PermissionCatalog.catalog();
        assertFalse(domains.isEmpty());
        assertEquals("仪表盘", domains.get(0).domain());
        assertTrue(domains.stream().anyMatch(d -> "节点操作".equals(d.domain())));
        Set<String> keys = new HashSet<>(PermissionCatalog.allKeys());
        assertEquals(keys.size(), PermissionCatalog.allKeys().size());
        assertTrue(keys.contains("ops:exec"));
        assertTrue(keys.contains("agent:secret:read"));
    }

    @Test
    void roleRequestAcceptsFrontendCamelCase() throws Exception {
        AuthAdminController.RoleRequest req = om.readValue("""
                {"name":"ops2","description":"x","permissions":["nodes:read"],
                 "scopeMode":"restricted","scopeGroups":["g1"],
                 "assetMode":"limited","assetLabels":[{"key":"biz","value":"pay"}]}
                """, AuthAdminController.RoleRequest.class);

        assertEquals("restricted", req.scopeMode());
        assertEquals(List.of("g1"), req.scopeGroups());
        assertEquals("limited", req.assetMode());
        assertEquals("pay", req.assetLabels().get(0).value);
    }

    @Test
    void roleRequestAcceptsGoSnakeCase() throws Exception {
        AuthAdminController.RoleRequest req = om.readValue("""
                {"name":"ops2","scope_mode":"restricted","scope_groups":["g1"],
                 "asset_mode":"all","asset_labels":[]}
                """, AuthAdminController.RoleRequest.class);

        assertEquals("restricted", req.scopeMode());
        assertEquals("all", req.assetMode());
        assertTrue(req.assetLabels().isEmpty());
    }

    @Test
    void passwordRequestsUseFrontendFieldNames() throws Exception {
        AuthAdminController.PasswordChange change = om.readValue(
                "{\"oldPassword\":\"old\",\"newPassword\":\"new\"}", AuthAdminController.PasswordChange.class);
        assertEquals("old", change.oldPassword());
        assertEquals("new", change.newPassword());

        AuthAdminController.PasswordRequest reset = om.readValue(
                "{\"newPassword\":\"new\"}", AuthAdminController.PasswordRequest.class);
        assertEquals("new", reset.newPassword());

        AuthAdminController.CreateUserRequest create = om.readValue(
                "{\"username\":\"alice\",\"display_name\":\"Alice\",\"password\":\"Abcdef12!\",\"roles\":[\"只读用户\"]}",
                AuthAdminController.CreateUserRequest.class);
        assertEquals("Alice", create.displayName());
    }
}
