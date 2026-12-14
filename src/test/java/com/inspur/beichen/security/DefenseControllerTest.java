package com.inspur.beichen.security;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 受控 fail2ban 入侵防御接口：状态、下发、任务与审计。 */
class DefenseControllerTest {

    private ConfigDocumentStore docs;
    private SecurityStore security;
    private DefenseStore defense;
    private NodeRegistry nodes;
    private AuditStore audit;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        docs = new ConfigDocumentStore(TestDb.newJdbc());
        security = new SecurityStore(docs, now::get);
        defense = new DefenseStore(docs, now::get);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        registerNode("web-01", "g1", "10.0.0.1");
        registerNode("db-01", "g2", "10.0.0.3");
        registerNode("old-01", "g1", "10.0.0.4");
    }

    private void registerNode(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private DefenseController controller() {
        return new DefenseController(security, defense, nodes, audit, now::get);
    }

    private static AuthPrincipal global(String... perms) {
        return new AuthPrincipal("admin", "admin", List.of(), List.of(perms), Scope.global(), 0);
    }

    private static AuthPrincipal restricted(String... perms) {
        return new AuthPrincipal("u1", "u1", List.of(), List.of(perms), Scope.restricted(List.of("g1")), 0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object o) {
        return (List<Map<String, Object>>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<DefenseTask> tasksOf(Object o) {
        return (List<DefenseTask>) o;
    }

    @Test
    void statusListMergesReportedStatusesAndCapabilitiesWithScope() {
        security.saveDefenseStatus("web-01", status("web-01", true, true, true));
        defense.saveCap("web-01", true);
        defense.saveCap("old-01", true);
        defense.saveCap("db-01", true);
        nodes.setDisplayName("web-01", "Web 主节点");

        ResponseEntity<?> res = controller().statuses(restricted("security:read"));
        assertEquals(200, res.getStatusCode().value());
        List<Map<String, Object>> statuses = listOf(body(res).get("statuses"));
        Map<String, Map<String, Object>> byNode = new LinkedHashMap<>();
        for (Map<String, Object> s : statuses) {
            byNode.put((String) s.get("node"), s);
        }
        assertEquals(2, byNode.size(), "受限范围只看到 g1 节点，db-01 被过滤");
        Map<String, Object> web = byNode.get("web-01");
        assertEquals(true, web.get("agentSupported"));
        assertEquals(true, web.get("running"));
        assertEquals("10.0.0.1", web.get("nodeIp"));
        assertEquals("Web 主节点", web.get("displayName"));

        Map<String, Object> old = byNode.get("old-01");
        assertEquals(true, old.get("agentSupported"));
        assertEquals(false, old.get("supported"), "未上报状态的 synthetic 节点默认 false");
        assertEquals(false, old.get("installed"));
        assertEquals(false, old.get("managedJail"));
        assertNotNull(old.get("nodeIp"));
    }

    @Test
    void statusSingleReturnsDefaultForUnknownButHonorsScopeForRegisteredNode() {
        ResponseEntity<?> unknown = controller().status("ghost", global("security:read"));
        assertEquals(200, unknown.getStatusCode().value());
        assertEquals("ghost", body(unknown).get("node"));
        assertEquals(false, body(unknown).get("agentSupported"));
        assertEquals(false, body(unknown).get("supported"));

        ResponseEntity<?> denied = controller().status("db-01", restricted("security:read"));
        assertEquals(403, denied.getStatusCode().value());
        assertEquals("无权访问该节点分组", body(denied).get("error"));
        assertEquals("security:read", body(denied).get("permission"));
        assertEquals("g2", body(denied).get("group"));

        ResponseEntity<?> allowed = controller().status("web-01", restricted("security:read"));
        assertEquals(200, allowed.getStatusCode().value());
    }

    private static DefenseStatus status(String node, boolean installed, boolean running, boolean managed) {
        DefenseStatus s = new DefenseStatus();
        s.node = node;
        s.supported = true;
        s.installed = installed;
        s.running = running;
        s.managedJail = managed;
        s.jails = List.of("yingzhao-monitor-sshd");
        s.bannedIps = List.of("1.2.3.4");
        s.firewallAction = "iptables";
        s.firewallVerified = true;
        s.updatedAt = 123;
        return s;
    }

    @Test
    void actionValidatesOrderAndCreatesTaskWithWhitelistAndAudit() {
        DefenseController c = controller();
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/security/defense/web-01/enable");
        req.setRemoteAddr("10.1.2.3:1234");

        ResponseEntity<?> badAction = c.action("web-01", "reboot", global("security:write"), req);
        assertEquals(400, badAction.getStatusCode().value());
        assertEquals("不支持的动作，仅支持 enable/disable/status", body(badAction).get("error"));

        ResponseEntity<?> missingNode = c.action("ghost", "enable", global("security:write"), req);
        assertEquals(404, missingNode.getStatusCode().value());
        assertEquals("节点不存在", body(missingNode).get("error"));

        defense.saveCap("web-01", false);
        ResponseEntity<?> needUpgrade = c.action("web-01", "enable", global("security:write"), req);
        assertEquals(409, needUpgrade.getStatusCode().value());
        assertEquals(true, body(needUpgrade).get("needAgentUpgrade"));
        assertEquals("节点 Agent 不支持防护指令，请先升级 Agent", body(needUpgrade).get("error"));

        defense.saveCap("web-01", true);
        nodes.get("web-01").orElseThrow().status = "offline";
        ResponseEntity<?> offline = c.action("web-01", "enable", global("security:write"), req);
        assertEquals(400, offline.getStatusCode().value());
        assertEquals("节点当前不在线，无法下发防护指令", body(offline).get("error"));

        nodes.get("web-01").orElseThrow().status = "online";
        ResponseEntity<?> res = c.action("web-01", "ENABLE", global("security:write"), req);
        assertEquals(202, res.getStatusCode().value());
        Map<String, Object> task = (Map<String, Object>) body(res).get("task");
        assertTrue(((String) task.get("id")).matches("dfn-\\d+-[0-9a-f]{6,8}"));
        assertEquals("web-01", task.get("node"));
        assertEquals("enable", task.get("type"));
        assertEquals("queued", task.get("state"));
        assertEquals(now.get(), task.get("createdAt"));
        assertEquals(now.get() + DefenseStore.TASK_TTL_MS, task.get("expiresAt"));
        assertEquals("admin", task.get("operator"));
        assertEquals("10.1.2.3", task.get("operatorIP"));

        String id = (String) task.get("id");
        DefenseTask stored = defense.get(id);
        assertEquals(List.of("127.0.0.1", "::1", "10.1.2.3"), stored.ignoreIPs);

        List<AuditEvent> logs = audit.list(10, null, "security");
        assertEquals(1, logs.size());
        assertEquals("intrusion_defense:enable", logs.get(0).action);
        assertEquals("admin", logs.get(0).user);
        assertEquals(202, logs.get(0).status);
        assertTrue(logs.get(0).detail.contains(id));
        assertTrue(logs.get(0).detail.contains("节点 web-01"));
        assertTrue(logs.get(0).detail.contains("127.0.0.1,::1,10.1.2.3"));
    }

    @Test
    void actionScopeEnforcedForRestrictedPrincipal() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/security/defense/db-01/enable");
        req.setRemoteAddr("10.1.2.3");
        ResponseEntity<?> denied = controller().action("db-01", "enable",
                restricted("security:write"), req);
        assertEquals(403, denied.getStatusCode().value());
        assertEquals("无权访问该节点分组", body(denied).get("error"));
        assertTrue(defense.list(null).isEmpty(), "越权请求不得创建任务");
    }

    @Test
    void tasksListFiltersByNodeAndScope() {
        DefenseCommand cmd1 = new DefenseCommand();
        cmd1.id = "d1";
        cmd1.node = "web-01";
        cmd1.type = "enable";
        cmd1.ignoreIPs = List.of("127.0.0.1");
        defense.create(cmd1, "admin", "10.1.2.3");
        now.addAndGet(1000);
        DefenseCommand cmd2 = new DefenseCommand();
        cmd2.id = "d2";
        cmd2.node = "db-01";
        cmd2.type = "disable";
        cmd2.ignoreIPs = List.of("127.0.0.1");
        defense.create(cmd2, "admin", "10.1.2.3");

        ResponseEntity<?> all = controller().tasks(null, restricted("security:read"));
        List<DefenseTask> tasks = tasksOf(body(all).get("tasks"));
        assertEquals(1, tasks.size());
        assertEquals("d1", tasks.get(0).id);
        assertEquals("web-01", tasks.get(0).node);

        ResponseEntity<?> filtered = controller().tasks("web-01", global("security:read"));
        assertEquals(1, tasksOf(body(filtered).get("tasks")).size());
        ResponseEntity<?> none = controller().tasks("web-02", global("security:read"));
        assertEquals(0, tasksOf(body(none).get("tasks")).size());

        ResponseEntity<?> deniedPath = controller().tasksByNode("db-01", restricted("security:read"));
        assertEquals(403, deniedPath.getStatusCode().value());
        ResponseEntity<?> allowedPath = controller().tasksByNode("web-01", restricted("security:read"));
        assertEquals(200, allowedPath.getStatusCode().value());
        assertEquals(1, tasksOf(body(allowedPath).get("tasks")).size());
    }

    @Test
    void normalizeWhitelistIpHandlesPortsAndIpv6() {
        assertEquals("1.2.3.4", DefenseController.normalizeWhitelistIP("1.2.3.4:8080"));
        assertEquals("10.0.0.1", DefenseController.normalizeWhitelistIP(" 10.0.0.1 "));
        assertEquals("::1", DefenseController.normalizeWhitelistIP("[::1]:5555"));
        assertEquals("::1", DefenseController.normalizeWhitelistIP("::1"));
        assertEquals("", DefenseController.normalizeWhitelistIP(null));
    }

    @Test
    void permissionAnnotationsMatchPermissionMatrix() throws Exception {
        Map<String, String> expected = Map.of(
                "statuses", "security:read",
                "status", "security:read",
                "action", "security:write",
                "tasks", "security:read",
                "tasksByNode", "security:read");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            Method m = null;
            for (Method candidate : DefenseController.class.getDeclaredMethods()) {
                if (candidate.getName().equals(e.getKey())) {
                    m = candidate;
                }
            }
            assertNotNull(m, "missing method " + e.getKey());
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, e.getKey() + " 缺少 @RequirePermission");
            assertEquals(e.getValue(), rp.value());
        }
    }
}
