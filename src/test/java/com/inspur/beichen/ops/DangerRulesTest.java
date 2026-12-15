package com.inspur.beichen.ops;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 危险参数规则：命中要准、普通参数不能误报、理由必须是人话。 */
class DangerRulesTest {

    private static List<String> ruleNames(List<DangerRules.Finding> fs) {
        return fs.stream().map(DangerRules.Finding::rule).toList();
    }

    @Test
    void pushIntoPersistenceDirIsDangerous() {
        for (String path : List.of(
                "/etc/systemd/system/backdoor.service",
                "/etc/cron.d/x",
                "/etc/profile.d/evil.sh",
                "/root/.ssh/authorized_keys")) {
            List<DangerRules.Finding> fs = DangerRules.findings("file.push", Map.of("path", path));
            assertFalse(fs.isEmpty(), path + " 应被判为危险（写进去会被系统自己执行）");
        }
    }

    @Test
    void pushSensitiveFileIsDangerous() {
        List<DangerRules.Finding> fs = DangerRules.findings("file.push", Map.of("path", "/etc/shadow"));
        assertEquals(1, fs.size());
        assertEquals("push-sensitive-file", fs.get(0).rule());
        assertFalse(fs.get(0).reason().isBlank(), "命中必须带人话理由");
    }

    @Test
    void multipleRulesCanMatchSameAction() {
        List<DangerRules.Finding> fs = DangerRules.findings("file.push",
                Map.of("path", "/root/.ssh/authorized_keys"));
        assertEquals(2, fs.size(), "应同时命中目录与敏感文件两条");
        assertTrue(ruleNames(fs).containsAll(List.of("push-persistence-dir", "push-sensitive-file")));
    }

    @Test
    void normalPathsAreNotDangerous() {
        for (String path : List.of(
                "/opt/app/conf/app.conf",
                "/tmp/beichen-filepush/e2e.txt",
                "/etc/nginx/nginx.conf",
                "/etc/systemd/systemd-foo/x",
                "/etc/systemd/system-backup/x",
                "/etc/cron.daily-backup/x",
                "/home/deploy/.ssh/authorized_keys")) {
            List<DangerRules.Finding> fs = DangerRules.findings("file.push", Map.of("path", path));
            assertTrue(fs.isEmpty(), path + " 不该被判为危险");
        }
    }

    @Test
    void restartCriticalUnitIsDangerous() {
        for (String unit : List.of("sshd.service", "systemd-networkd.service", "monitor-agent.service")) {
            List<DangerRules.Finding> fs = DangerRules.findings("svc.restart", Map.of("unit", unit));
            assertEquals(1, fs.size(), unit + " 应命中关键单元规则");
            assertEquals("restart-critical-unit", fs.get(0).rule());
        }
    }

    @Test
    void normalServiceIsNotDangerous() {
        for (String unit : List.of("nginx.service", "mysql.service", "beichen-app.service", "redis@6379.service")) {
            List<DangerRules.Finding> fs = DangerRules.findings("svc.restart", Map.of("unit", unit));
            assertTrue(fs.isEmpty(), "普通服务 " + unit + " 不该被判为危险");
        }
    }

    @Test
    void otherKindsAndEmptyParamsHaveNoFindings() {
        assertTrue(DangerRules.findings("node.diagnostics", null).isEmpty());
        assertTrue(DangerRules.findings("svc.restart", Map.of()).isEmpty());
        assertTrue(DangerRules.findings("svc.status", Map.of("unit", "sshd.service")).isEmpty());
    }

    @Test
    void rulesAreSelfConsistent() {
        List<DangerRules.Rule> rules = DangerRules.rules();
        assertEquals(3, rules.size());
        for (DangerRules.Rule r : rules) {
            assertFalse(r.rule() == null || r.rule().isBlank(), "规则缺少标识");
            assertFalse(r.kind() == null || r.kind().isBlank(), "规则缺少动作");
            assertFalse(r.param() == null || r.param().isBlank(), "规则缺少参数名");
            assertFalse(r.values() == null || r.values().isEmpty(), "规则 " + r.rule() + " 没有取值清单");
            assertTrue(r.reason() != null && r.reason().length() >= 8, "规则 " + r.rule() + " 的理由太短");
        }
        assertTrue(rules.stream().anyMatch(r -> "restart-critical-unit".equals(r.rule())
                && "svc.restart".equals(r.kind())));
    }
}
