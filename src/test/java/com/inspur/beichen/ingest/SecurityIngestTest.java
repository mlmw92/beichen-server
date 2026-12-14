package com.inspur.beichen.ingest;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.alert.SecurityEventQueue;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.security.DefenseCommand;
import com.inspur.beichen.security.DefenseStore;
import com.inspur.beichen.security.DefenseTask;
import com.inspur.beichen.security.GuardRiskState;
import com.inspur.beichen.security.SecurityBaseline;
import com.inspur.beichen.security.SecurityEvent;
import com.inspur.beichen.security.SecurityStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 上报链路接入安全事件/基线/护栏风险/入侵防御状态、回执与指令下发。 */
class SecurityIngestTest {

    private SecurityStore security;
    private DefenseStore defense;
    private NodeRegistry nodes;
    private SecurityEventQueue queue;
    private IngestController controller;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        security = new SecurityStore(docs, now::get);
        defense = new DefenseStore(docs, now::get);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        queue = new SecurityEventQueue();
        AgentAuth auth = new AgentAuth(new LegacyConfig.AgentAuth(true, "agent-secret"));
        RemoteWriteClient writer = new RemoteWriteClient("http://127.0.0.1:1", "/api/v1/write", 1) {
            @Override
            public void write(List<Metric> metrics) {
            }
        };
        controller = new IngestController(auth, nodes, new MetricEnricher(), writer);
        controller.setSecurityEvents(queue);
        controller.setSecurityStore(security);
        controller.setDefenseStore(defense);
    }

    private static ReportPayload basePayload(String node, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = node;
        p.group = "g1";
        p.ip = ip;
        p.metrics = List.of();
        return p;
    }

    @Test
    void ingestsEventsBaselineGuardRisksAndDefenseStatus() {
        ReportPayload p = basePayload("web-01", "10.0.0.1");

        ReportPayload.SecurityEvent se = new ReportPayload.SecurityEvent();
        se.id = "web-01|sudo|1";
        se.category = "sudo_audit";
        se.severity = "warning";
        se.message = "sudo";
        se.user = "alice";
        se.timestamp = 12345;
        se.detail = Map.of("command", "sudo rm -rf /", "targetUser", "root");
        se.banInfo = null;
        p.securityEvents = List.of(se);

        ReportPayload.SecurityBaseline sb = new ReportPayload.SecurityBaseline();
        sb.score = 85;
        sb.checkedAt = 999;
        ReportPayload.SecurityBaselineItem it = new ReportPayload.SecurityBaselineItem();
        it.key = "ssh_root_login";
        it.name = "禁止 root 登录";
        it.pass = true;
        it.weight = 10;
        it.score = 10;
        sb.items = List.of(it);
        p.securityBaseline = sb;

        ReportPayload.GuardRisk gr = new ReportPayload.GuardRisk();
        gr.kind = "exec";
        gr.allowedDir = "/opt/app/bin";
        gr.exposed = "/opt/app/bin/app";
        gr.unit = "app.service";
        p.guardRisks = List.of(gr);

        ReportPayload.DefenseStatus ds = new ReportPayload.DefenseStatus();
        ds.supported = true;
        ds.installed = true;
        ds.running = true;
        ds.managedJail = true;
        ds.jails = List.of("yingzhao-monitor-sshd");
        ds.bannedIps = List.of("1.2.3.4");
        ds.firewallAction = "iptables";
        ds.firewallVerified = true;
        ds.updatedAt = 555;
        p.defenseStatus = ds;

        p.capabilities = new ReportPayload.Capabilities();
        p.capabilities.defense = true;
        p.capabilities.logSources = List.of();
        p.capabilities.ops = List.of();

        ResponseEntity<Map<String, Object>> res = controller.report("agent-secret", p);
        assertEquals(200, res.getStatusCode().value());
        assertEquals("ok", res.getBody().get("status"));

        // 事件落库：原始 sudo + 派生的高危命令 + 护栏风险派生事件，节点与 IP 兜底补齐
        List<SecurityEvent> events = security.events(0, null, null);
        assertEquals(3, events.size());
        SecurityEvent high = events.stream().filter(e -> "high_risk_cmd".equals(e.category)).findFirst().orElseThrow();
        assertEquals("web-01", high.node);
        assertEquals("10.0.0.1", high.nodeIp);
        assertEquals("sudo rm -rf /", high.detail.get("command"));
        SecurityEvent sudo = events.stream().filter(e -> "sudo_audit".equals(e.category)).findFirst().orElseThrow();
        assertEquals("web-01", sudo.node);
        assertEquals("10.0.0.1", sudo.nodeIp);
        SecurityEvent guard = events.stream().filter(e -> "guard_risk".equals(e.category)).findFirst().orElseThrow();
        assertEquals("critical", guard.severity);
        // 原有告警事件队列仍照常入队（原事件 node 为空由队列按既有逻辑丢弃）
        assertEquals(0, queue.eventsFor("web-01").size(), "原报告事件 node 为空，队列按既有行为丢弃");

        SecurityBaseline baseline = security.baselines().get(0);
        assertEquals("web-01", baseline.node);
        assertEquals("10.0.0.1", baseline.nodeIp);
        assertEquals(85, baseline.score);
        assertEquals(1, baseline.items.size());

        GuardRiskState risk = security.getGuardRisks("web-01");
        assertTrue(risk.reported);
        assertEquals(1, risk.risks.size());
        assertEquals("exec", risk.risks.get(0).kind);

        assertEquals(true, security.getDefenseStatus("web-01").running);
        assertEquals(true, security.getDefenseStatus("web-01").firewallVerified);
        assertTrue(defense.getCap("web-01"));
        assertTrue(defense.allCaps().containsKey("web-01"));
        assertFalse(res.getBody().containsKey("defense"), "没有待下发任务时不下发 defense");
    }

    @Test
    void missingGuardRisksFieldIsStoredAsNotReported() {
        ReportPayload p = basePayload("old-01", "10.0.0.4");
        controller.report("agent-secret", p);

        GuardRiskState state = security.getGuardRisks("old-01");
        assertFalse(state.reported, "未上报字段必须与已检查无风险区分");
        assertTrue(state.risks.isEmpty());
    }

    @Test
    void deliversQueuedDefenseCommandOnlyWhenCapabilityDeclared() {
        DefenseCommand cmd = new DefenseCommand();
        cmd.id = "d1";
        cmd.node = "web-01";
        cmd.type = "enable";
        cmd.ignoreIPs = List.of("127.0.0.1", "::1", "10.0.0.9");
        defense.create(cmd, "admin", "10.0.0.9");

        ReportPayload noCap = basePayload("web-01", "10.0.0.1");
        ResponseEntity<Map<String, Object>> first = controller.report("agent-secret", noCap);
        assertFalse(first.getBody().containsKey("defense"));
        assertEquals("queued", defense.get("d1").state, "未声明能力不领取任务");

        ReportPayload withCap = basePayload("web-01", "10.0.0.1");
        withCap.capabilities = new ReportPayload.Capabilities();
        withCap.capabilities.defense = true;
        ResponseEntity<Map<String, Object>> second = controller.report("agent-secret", withCap);
        assertTrue(second.getBody().containsKey("defense"));
        DefenseCommand delivered = (DefenseCommand) second.getBody().get("defense");
        assertEquals("d1", delivered.id);
        assertEquals("enable", delivered.type);
        assertEquals("web-01", delivered.node);
        assertEquals(List.of("127.0.0.1", "::1", "10.0.0.9"), delivered.ignoreIPs);
        assertEquals("delivered", defense.get("d1").state);
    }

    @Test
    void handlesDefenseResultReceiptsAndExpiresOverdueTasks() {
        DefenseCommand cmd = new DefenseCommand();
        cmd.id = "d1";
        cmd.node = "web-01";
        cmd.type = "enable";
        cmd.ignoreIPs = List.of("127.0.0.1");
        defense.create(cmd, "admin", "10.0.0.9");
        defense.take("web-01");

        ReportPayload running = basePayload("web-01", "10.0.0.1");
        running.defenseResult = new ReportPayload.DefenseResult();
        running.defenseResult.commandId = "d1";
        running.defenseResult.state = "running";
        running.defenseResult.message = "执行中";
        running.defenseResult.updatedAt = 1;
        controller.report("agent-secret", running);
        assertEquals("running", defense.get("d1").state);
        assertEquals("执行中", defense.get("d1").message);

        ReportPayload done = basePayload("web-01", "10.0.0.1");
        done.defenseResult = new ReportPayload.DefenseResult();
        done.defenseResult.commandId = "d1";
        done.defenseResult.state = "succeeded";
        done.defenseResult.message = "已启用";
        done.defenseResult.updatedAt = 2;
        controller.report("agent-secret", done);
        DefenseTask task = defense.get("d1");
        assertEquals("succeeded", task.state);
        assertEquals("已启用", task.message);
        assertTrue(task.doneAt > 0);

        // 下一次上报触发超时回收
        DefenseCommand old = new DefenseCommand();
        old.id = "d2";
        old.node = "web-02";
        old.type = "status";
        old.ignoreIPs = List.of("127.0.0.1");
        old.createdAt = now.get();
        old.expiresAt = now.get() + 1000;
        defense.create(old, "admin", "");
        now.addAndGet(2000);
        ReportPayload web02 = basePayload("web-02", "10.0.0.2");
        controller.report("agent-secret", web02);
        assertEquals("expired", defense.get("d2").state);
    }
}
