package com.inspur.beichen.approval;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 审批开关、受管入口与判定规则。 */
class ApprovalConfigTest {

    @Test
    void defaultsAreClosedWithAllKnownEntries() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        assertFalse(cfg.enabled, "默认关闭，避免单管理员部署被锁死");
        assertEquals(30, cfg.ttlMinutes);
        assertEquals(500, cfg.maxRequests);
        assertEquals(List.of(
                ApprovalConfig.ENTRY_AGENT_UPGRADE,
                ApprovalConfig.ENTRY_DEFENSE,
                ApprovalConfig.ENTRY_DOCKER_WRITE,
                ApprovalConfig.ENTRY_OPS_WRITE,
                ApprovalConfig.ENTRY_SYSTEM_UPGRADE), cfg.requireFor);
        assertEquals(30 * 60_000L, cfg.ttlMillis());
    }

    @Test
    void normalizeTrimsDeduplicatesSortsAndClamps() {
        ApprovalConfig cfg = new ApprovalConfig();
        cfg.requireFor = List.of(" defense ", "defense", "", "ops:write");
        cfg.ttlMinutes = 0;
        cfg.maxRequests = 1;

        cfg.normalize();

        assertEquals(List.of("defense", "ops:write"), cfg.requireFor);
        assertEquals(1, cfg.ttlMinutes, "0 会退化成立即过期，必须夹到下限");
        assertEquals(10, cfg.maxRequests);

        cfg.ttlMinutes = 99999;
        cfg.maxRequests = 99999;
        cfg.normalize();
        assertEquals(1440, cfg.ttlMinutes);
        assertEquals(5000, cfg.maxRequests);
    }

    @Test
    void requiresApprovalOnlyWhenEnabledAndMatched() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = false;
        assertFalse(cfg.requiresApproval(ApprovalConfig.ENTRY_DEFENSE, true));

        cfg.enabled = true;
        assertTrue(cfg.requiresApproval(ApprovalConfig.ENTRY_DEFENSE, true));
        assertTrue(cfg.requiresApproval("svc.restart", false), "ops:write 只拦写类动作");
        assertFalse(cfg.requiresApproval("svc.status", true), "只读 ops 动作不拦");
        assertTrue(cfg.requiresApproval("defense", true));
    }

    @Test
    void exactOpsEntryOnlyMatchesThatAction() {
        ApprovalConfig cfg = new ApprovalConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of("ops:svc.restart");

        assertTrue(cfg.requiresApproval("svc.restart", false));
        assertFalse(cfg.requiresApproval("node.diagnostics", true));
        assertFalse(cfg.requiresApproval(ApprovalConfig.ENTRY_DEFENSE, true));
    }

    @Test
    void underlyingPermissionMatchesGoContract() {
        assertEquals("security:write", ApprovalConfig.underlyingPerm(ApprovalConfig.ENTRY_DEFENSE));
        assertEquals("system:upgrade", ApprovalConfig.underlyingPerm(ApprovalConfig.ENTRY_SYSTEM_UPGRADE));
        assertEquals("agent:upgrade", ApprovalConfig.underlyingPerm(ApprovalConfig.ENTRY_AGENT_UPGRADE));
        assertEquals("docker:write", ApprovalConfig.underlyingPerm(ApprovalConfig.ENTRY_DOCKER_WRITE));
        assertEquals("ops:exec", ApprovalConfig.underlyingPerm(ApprovalConfig.ENTRY_OPS_WRITE));
        assertEquals("ops:exec", ApprovalConfig.underlyingPerm("ops:svc.restart"));
        assertEquals("", ApprovalConfig.underlyingPerm("unknown"));
    }

    @Test
    void knownEntriesAndLabelsAreStable() {
        assertEquals(List.of(
                ApprovalConfig.ENTRY_AGENT_UPGRADE,
                ApprovalConfig.ENTRY_DEFENSE,
                ApprovalConfig.ENTRY_DOCKER_WRITE,
                ApprovalConfig.ENTRY_OPS_WRITE,
                ApprovalConfig.ENTRY_SYSTEM_UPGRADE), ApprovalConfig.knownEntries());
        assertEquals("入侵防御处置下发（封禁/解封）", ApprovalConfig.entryLabel(ApprovalConfig.ENTRY_DEFENSE));
        assertEquals("custom", ApprovalConfig.entryLabel("custom"));
    }
}
