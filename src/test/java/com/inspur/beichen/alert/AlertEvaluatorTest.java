package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 阈值告警评估：条件持续 For 时长后触发，条件消失后恢复；
 * 作用分组/范围、静默、周期静默与停用规则都不产生事件。
 */
class AlertEvaluatorTest {

    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private final RuleStoreTest.FakeStore rulesDoc = new RuleStoreTest.FakeStore();
    private final RuleStoreTest.FakeStore seedDoc = new RuleStoreTest.FakeStore();
    private final FakeVm vm = new FakeVm();
    private final RecordingStore events = new RecordingStore();
    private final NodeRegistry nodes = new NodeRegistry(new MemoryNodeStore());
    private RuleStore rules;
    private AlertEvaluator evaluator;

    @BeforeEach
    void setUp() {
        new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml")
                .save("[]".getBytes(StandardCharsets.UTF_8), "test");
        // 标记全部内置规则已播种：评估器测试只关心自己创建的规则，
        // 否则默认规则（如「主机离线」）会一起参与评估，干扰事件计数。
        StringBuilder seeded = new StringBuilder();
        for (String name : AlertTemplates.seededNames()) {
            seeded.append("- ").append(name).append('\n');
        }
        new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml")
                .save(seeded.toString().getBytes(StandardCharsets.UTF_8), "test");
        rules = new RuleStore(
                new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml"),
                clock::get);
        registerNode("n1", "prod", "10.0.0.1");
        evaluator = new AlertEvaluator(rules, nodes, vm, events, clock::get);
    }

    private void registerNode(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private AlertRule createRule(AlertRule.Builder builder) {
        return rules.create(builder.name("CPU 高").severity("warning").metric("cpu_usage")
                .operator(">").threshold(90).forDuration("5m").scope("all").enabled(true).build());
    }

    private void sample(String metric, double value) {
        vm.samples.put(metric, List.of(new Series(new LinkedHashMap<>(), List.of(new Point(clock.get(), value)))));
    }

    @Test
    void firesOnlyAfterForDuration() {
        createRule(AlertRule.builder());
        sample("cpu_usage", 95);

        assertEquals(0, evaluator.evaluateOnce(), "刚满足条件时只进入 pending");
        clock.addAndGet(4 * 60_000);
        assertEquals(0, evaluator.evaluateOnce(), "未满 5 分钟不触发");
        clock.addAndGet(60_000);
        assertEquals(1, evaluator.evaluateOnce(), "满 5 分钟后触发");

        AlertEvent ev = events.added.get(0);
        assertEquals("firing", ev.state());
        assertEquals("n1", ev.node());
        assertEquals("10.0.0.1", ev.nodeIp());
        assertEquals(95, ev.value());
        assertEquals(clock.get(), ev.startsAt());
        assertTrue(ev.message().contains("cpu_usage"));
        assertTrue(ev.message().contains("95.00"));
        assertTrue(ev.message().contains("阈值 90.00"));
    }

    @Test
    void resolvesWhenConditionClears() {
        AlertRule rule = createRule(AlertRule.builder());
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        sample("cpu_usage", 80);
        clock.addAndGet(60_000);
        assertEquals(1, evaluator.evaluateOnce(), "条件消失产生恢复事件");

        AlertEvent ev = events.added.get(1);
        assertEquals("resolved", ev.state());
        assertEquals(80, ev.value());
        assertEquals(clock.get(), ev.endsAt());
        assertTrue(ev.message().contains("已恢复"));
    }

    @Test
    void firesPerInstance() {
        createRule(AlertRule.builder());
        vm.samples.put("cpu_usage", List.of(
                new Series(new LinkedHashMap<>(Map.of("instance", "a")), List.of(new Point(clock.get(), 95))),
                new Series(new LinkedHashMap<>(Map.of("instance", "b")), List.of(new Point(clock.get(), 96)))));
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(2, evaluator.evaluateOnce());
        assertEquals(List.of("a", "b"), events.added.stream().map(AlertEvent::instance).sorted().toList());
    }

    @Test
    void skipsRuleOutsideGroupOrScope() {
        createRule(AlertRule.builder().group("other"));
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(0, evaluator.evaluateOnce());

        rules.list().forEach(r -> rules.delete(r.id()));
        rules.create(AlertRule.builder().name("CPU 高").severity("warning").metric("cpu_usage")
                .operator(">").threshold(90).forDuration("5m").scope("specified")
                .nodes(List.of("n2")).enabled(true).build());
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(0, evaluator.evaluateOnce());
    }

    @Test
    void skipsDisabledSilencedAndQuietPeriodRules() {
        AlertRule rule = createRule(AlertRule.builder());
        sample("cpu_usage", 95);

        rules.update(rule.withEnabled(false));
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(0, evaluator.evaluateOnce());

        rules.update(rule.withEnabled(true).withSilence(true, 0L));
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(0, evaluator.evaluateOnce(), "静默未设截止时间表示一直静默");

        rules.update(rule.withEnabled(true).withSilence(false, null).toBuilder()
                .quietPeriods(List.of(new QuietPeriod(List.of(), "00:00", "23:59"))).build());
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(0, evaluator.evaluateOnce(), "周期静默命中时跳过评估");
    }

    @Test
    void disablingRuleClosesFiringAlerts() {
        AlertRule rule = createRule(AlertRule.builder());
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(1, events.added.size());

        rules.update(rule.withEnabled(false));
        clock.addAndGet(60_000);
        assertEquals(1, evaluator.evaluateOnce(), "停用规则后关闭遗留 firing");

        AlertEvent ev = events.added.get(1);
        assertEquals("resolved", ev.state());
        assertTrue(ev.message().contains("规则已停用或删除"));
    }

    @Test
    void nodeOfflineFiresAfterForAndResolvesWhenOnline() {
        rules.create(AlertRule.builder().name("主机离线").type("node_offline")
                .severity("critical").forDuration("5m").scope("all").enabled(true).build());
        Node node = nodes.get("n1").orElseThrow();
        node.status = "offline";
        node.lastSeen = clock.get() - 120_000;

        assertEquals(0, evaluator.evaluateOnce());
        clock.addAndGet(5 * 60_000);
        assertEquals(1, evaluator.evaluateOnce());

        AlertEvent fired = events.added.get(0);
        assertEquals("firing", fired.state());
        assertEquals("n1", fired.node());
        assertEquals(0, fired.value());
        assertTrue(fired.message().contains("已离线"));
        assertTrue(fired.message().contains("最近心跳"));

        node.status = "online";
        clock.addAndGet(15_000);
        assertEquals(1, evaluator.evaluateOnce());
        AlertEvent resolved = events.added.get(1);
        assertEquals("resolved", resolved.state());
        assertTrue(resolved.message().contains("恢复正常在线"));
    }

    @Test
    void nodeOfflineEscalationUsesSpecificMessage() {
        rules.create(AlertRule.builder().name("主机离线").type("node_offline")
                .severity("warning").forDuration("0s").scope("all").enabled(true)
                .notify(List.of("webhook"))
                .escalation(new Escalation(true, 1, "critical", 0, List.of())).build());
        Node node = nodes.get("n1").orElseThrow();
        node.status = "offline";

        evaluator.evaluateOnce();
        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();

        assertEquals(1, notified.size());
        assertTrue(notified.get(0).message().startsWith("[告警升级]"), notified.get(0).message());
        assertTrue(notified.get(0).message().contains("持续离线超过升级阈值"),
                notified.get(0).message());
        assertEquals("critical", notified.get(0).severity());
        assertEquals(List.of("webhook"), notified.get(0).notifyChannels());
    }

    @Test
    void serviceDownFiresAndResolves() {
        rules.create(AlertRule.builder().name("MySQL 服务离线").type("service_down").service("mysql")
                .severity("critical").forDuration("3m").scope("all").enabled(true).build());
        vm.lookback.put("mysql_instance_up",
                List.of(upSample("10.0.0.10:3306", clock.get(), 0)));

        assertEquals(0, evaluator.evaluateOnce());
        clock.addAndGet(3 * 60_000);
        // 存活指标每轮都会刷新；样本时间需落在新鲜窗口内。
        vm.lookback.put("mysql_instance_up",
                List.of(upSample("10.0.0.10:3306", clock.get(), 0)));
        assertEquals(1, evaluator.evaluateOnce());

        AlertEvent fired = events.added.get(0);
        assertEquals("firing", fired.state());
        assertEquals("10.0.0.10:3306", fired.instance());
        assertTrue(fired.message().contains("服务离线"));
        assertTrue(fired.message().contains("mysql_instance_up=0.00"));

        vm.lookback.put("mysql_instance_up",
                List.of(upSample("10.0.0.10:3306", clock.get(), 1)));
        clock.addAndGet(15_000);
        assertEquals(1, evaluator.evaluateOnce());
        assertEquals("resolved", events.added.get(1).state());
        assertTrue(events.added.get(1).message().contains("已恢复正常"));
    }

    @Test
    void serviceDownUsesLatestSamplePerInstance() {
        rules.create(AlertRule.builder().name("Redis 服务离线").type("service_down").service("redis")
                .severity("critical").forDuration("0s").scope("all").enabled(true).build());
        // 同一实例同时存在旧 up=0 与新 up=1：以最新样本为准，不应误报离线；
        // 另一个实例确实离线，仍应正常触发。
        vm.lookback.put("redis_instance_up", List.of(
                upSample("127.0.0.1:6379", clock.get() - 1_000, 0),
                upSample("127.0.0.1:6379", clock.get(), 1),
                upSample("127.0.0.1:6380", clock.get(), 0)));

        assertEquals(1, evaluator.evaluateOnce());
        assertEquals("127.0.0.1:6380", events.added.get(0).instance());
    }

    private Series upSample(String instance, long timestamp, double value) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (!instance.isEmpty()) {
            labels.put("instance", instance);
        }
        return new Series(labels, List.of(new Point(timestamp, value)));
    }

    @Test
    void roleChangeFiresOnSwitchAndResolvesWhenStable() {
        rules.create(AlertRule.builder().name("MySQL 主从切换").type("role_change").service("mysql")
                .severity("warning").forDuration("0s").scope("all").enabled(true).build());
        vm.lookback.put("mysql_instance_up",
                List.of(roleSample("10.0.0.10:3306", "PRIMARY", "cluster", clock.get())));

        assertEquals(0, evaluator.evaluateOnce(), "首次采集只记录基线");
        clock.addAndGet(15_000);
        vm.lookback.put("mysql_instance_up",
                List.of(roleSample("10.0.0.10:3306", "SECONDARY", "cluster", clock.get())));
        assertEquals(1, evaluator.evaluateOnce());

        AlertEvent fired = events.added.get(0);
        assertEquals("firing", fired.state());
        assertEquals("10.0.0.10:3306", fired.instance());
        assertTrue(fired.message().contains("发生角色切换"));
        assertTrue(fired.message().contains("主库(PRIMARY) -> 从库(SECONDARY)"));

        clock.addAndGet(15_000);
        vm.lookback.put("mysql_instance_up",
                List.of(roleSample("10.0.0.10:3306", "SECONDARY", "cluster", clock.get())));
        assertEquals(1, evaluator.evaluateOnce());
        assertEquals("resolved", events.added.get(1).state());
        assertTrue(events.added.get(1).message().contains("角色已稳定为 从库(SECONDARY)"));
    }

    @Test
    void roleChangeIgnoresOtherTopology() {
        rules.create(AlertRule.builder().name("MySQL 主从切换").type("role_change").service("mysql")
                .topology("cluster").severity("warning").forDuration("0s").scope("all").enabled(true).build());
        vm.lookback.put("mysql_instance_up", List.of(
                roleSample("10.0.0.10:3306", "PRIMARY", "standalone", clock.get()),
                roleSample("10.0.0.11:3306", "PRIMARY", "cluster", clock.get())));
        evaluator.evaluateOnce();
        clock.addAndGet(15_000);
        vm.lookback.put("mysql_instance_up", List.of(
                roleSample("10.0.0.10:3306", "SECONDARY", "standalone", clock.get()),
                roleSample("10.0.0.11:3306", "SECONDARY", "cluster", clock.get())));

        assertEquals(1, evaluator.evaluateOnce(), "拓扑不匹配的实例只更新基线，不触发");
        assertEquals("10.0.0.11:3306", events.added.get(0).instance());
    }

    private Series roleSample(String instance, String role, String topology, long timestamp) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("instance", instance);
        labels.put("role", role);
        labels.put("topology", topology);
        labels.put("group", "grp");
        return new Series(labels, List.of(new Point(timestamp, 1)));
    }

    @Test
    void clusterFaultFiresForEveryMemberAndResolvesWhenHealthy() {
        rules.create(AlertRule.builder().name("MySQL 集群状态损坏").type("cluster_fault")
                .service("mysql").severity("critical").forDuration("0s").scope("all").enabled(true).build());
        vm.lookback.put("mysql_instance_up", List.of(
                roleSample("a", "PRIMARY", "cluster", clock.get()),
                roleSample("b", "SECONDARY", "cluster", clock.get())));
        assertEquals(0, evaluator.evaluateOnce(), "单主一从是健康集群");

        clock.addAndGet(15_000);
        vm.lookback.put("mysql_instance_up", List.of(
                roleSample("a", "PRIMARY", "cluster", clock.get()),
                roleSample("b", "PRIMARY", "cluster", clock.get())));
        assertEquals(2, evaluator.evaluateOnce(), "疑似脑裂时为每个成员触发");
        assertTrue(events.added.get(0).message().contains("状态损坏"));
        assertTrue(events.added.get(0).message().contains("疑似脑裂"));

        clock.addAndGet(15_000);
        vm.lookback.put("mysql_instance_up", List.of(
                roleSample("a", "PRIMARY", "cluster", clock.get()),
                roleSample("b", "SECONDARY", "cluster", clock.get())));
        assertEquals(2, evaluator.evaluateOnce());
        assertEquals("resolved", events.added.get(2).state());
        assertTrue(events.added.get(2).message().contains("已恢复正常"));
    }

    @Test
    void securityEventFiresOncePerRuleAndEvent() {
        SecurityEventQueue queue = new SecurityEventQueue();
        evaluator.setSecurityEvents(queue);
        rules.create(AlertRule.builder().name("SSH 暴力破解").type("security_event")
                .category("ssh_bruteforce").severity("critical").forDuration("0s")
                .scope("all").enabled(true).build());
        queue.add(List.of(securityEvent("n1", "e1", "ssh_bruteforce", "检测到 5 次失败登录")));

        assertEquals(1, evaluator.evaluateOnce());
        AlertEvent fired = events.added.get(0);
        assertEquals("security-rule-e1", fired.id());
        assertEquals("security_event", fired.metric());
        assertEquals("==", fired.operator());
        assertEquals(1, fired.threshold());
        assertEquals(1, fired.value());
        assertEquals("n1", fired.node());
        assertEquals("e1", fired.instance());
        assertEquals("检测到 5 次失败登录", fired.message());

        // 同一条事件再次上报也不重复触发（按 rule|node|eventId 去重）。
        queue.add(List.of(securityEvent("n1", "e1", "ssh_bruteforce", "检测到 5 次失败登录")));
        assertEquals(0, evaluator.evaluateOnce());
    }

    @Test
    void securityEventSkipsSshAuditNoiseAndUsesCategoryName() {
        SecurityEventQueue queue = new SecurityEventQueue();
        evaluator.setSecurityEvents(queue);
        rules.create(AlertRule.builder().name("全部安全事件").type("security_event")
                .severity("warning").forDuration("0s").scope("all").enabled(true).build());

        ReportPayload.SecurityEvent noise = securityEvent("n1", "e1", "ssh_audit", "");
        noise.detail = Map.of("result", "failed");
        queue.add(List.of(noise, securityEvent("n1", "e2", "fim", "")));

        assertEquals(1, evaluator.evaluateOnce(), "登录失败噪声只留日志，不触发告警");
        assertTrue(events.added.get(0).message().contains("文件完整性"));
        assertEquals("e2", events.added.get(0).instance());
    }

    private ReportPayload.SecurityEvent securityEvent(String node, String id, String category,
                                                      String message) {
        ReportPayload.SecurityEvent e = new ReportPayload.SecurityEvent();
        e.node = node;
        e.id = id;
        e.category = category;
        e.message = message;
        e.nodeIp = "10.0.0.1";
        return e;
    }

    @Test
    void promqlFiresPerSeriesAndResolvesWhenSeriesDisappears() {
        rules.create(AlertRule.builder().name("PromQL 规则").type("promql").expr("up == 0")
                .severity("warning").forDuration("0s").scope("all").enabled(true).build());
        vm.promql = List.of(new Series(new LinkedHashMap<>(Map.of("node", "n1", "job", "api")),
                List.of(new Point(clock.get(), 95))));

        assertEquals(1, evaluator.evaluateOnce());
        AlertEvent fired = events.added.get(0);
        assertEquals("firing", fired.state());
        assertEquals("n1", fired.node());
        assertEquals("up == 0", fired.metric());
        assertEquals(95, fired.value());
        assertTrue(fired.message().contains("命中"));
        assertTrue(fired.message().contains("job=api"));

        vm.promql = List.of();
        assertEquals(1, evaluator.evaluateOnce());
        AlertEvent resolved = events.added.get(1);
        assertEquals("resolved", resolved.state());
        assertTrue(resolved.message().contains("已恢复"));
    }

    @Test
    void promqlQueryFailureKeepsPreviousState() {
        rules.create(AlertRule.builder().name("PromQL 规则").type("promql").expr("up == 0")
                .severity("warning").forDuration("0s").scope("all").enabled(true).build());
        vm.promql = List.of(new Series(new LinkedHashMap<>(Map.of("node", "n1")),
                List.of(new Point(clock.get(), 1))));
        assertEquals(1, evaluator.evaluateOnce());

        vm.promqlError = new RuntimeException("时序库抖动");
        assertEquals(0, evaluator.evaluateOnce(), "查询失败既不触发也不恢复");

        vm.promqlError = null;
        vm.promql = List.of();
        assertEquals(1, evaluator.evaluateOnce(), "下一轮正常查询后才恢复");
        assertEquals("resolved", events.added.get(1).state());
    }

    @Test
    void promqlSeriesWithoutNodeBypassesNodeScope() {
        rules.create(AlertRule.builder().name("PromQL 规则").type("promql").expr("sum(up) == 0")
                .severity("warning").forDuration("0s").scope("specified")
                .nodes(List.of("n2")).enabled(true).build());
        vm.promql = List.of(new Series(new LinkedHashMap<>(), List.of(new Point(clock.get(), 1))));

        assertEquals(1, evaluator.evaluateOnce(), "集群级序列不受节点范围限制");
        assertTrue(events.added.get(0).message().contains("(全局)"));
    }

    @Test
    void promqlTruncatesAtTwoHundredSeries() {
        rules.create(AlertRule.builder().name("PromQL 规则").type("promql").expr("up == 0")
                .severity("warning").forDuration("0s").scope("all").enabled(true).build());
        List<Series> many = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            many.add(new Series(new LinkedHashMap<>(Map.of("node", "n1", "i", String.valueOf(i))),
                    List.of(new Point(clock.get(), 1))));
        }
        vm.promql = many;

        assertEquals(200, evaluator.evaluateOnce(), "单轮最多处理 200 条序列");
    }

    @Test
    void escalatesAfterThresholdAndRepeatsWithoutNewEvents() {
        createRule(AlertRule.builder()
                .escalation(new Escalation(true, 5, "critical", 10, List.of("webhook"))));
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(1, events.added.size(), "首次触发写入一条事件");

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);

        clock.addAndGet(4 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(0, notified.size(), "未到升级时长不发送");

        clock.addAndGet(2 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(1, notified.size());
        AlertEvent escalated = notified.get(0);
        assertEquals("critical", escalated.severity());
        assertTrue(escalated.message().startsWith("[告警升级]"), escalated.message());
        assertEquals(List.of("webhook"), escalated.notifyChannels());
        assertEquals(1, events.added.size(), "升级只通知，不落新事件");

        clock.addAndGet(9 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(1, notified.size(), "未到重复间隔不提醒");

        clock.addAndGet(2 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(2, notified.size());
        assertTrue(notified.get(1).message().startsWith("[重复提醒]"));
        assertEquals("critical", notified.get(1).severity());
        assertEquals(1, events.added.size());
    }

    @Test
    void escalationFallsBackToRuleChannelsAndStopsAfterResolve() {
        createRule(AlertRule.builder().notify(List.of("webhook"))
                .escalation(new Escalation(true, 0, "", 5, List.of())));
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();
        assertEquals(1, notified.size());
        assertEquals("warning", notified.get(0).severity());
        assertEquals(List.of("webhook"), notified.get(0).notifyChannels(),
                "升级渠道为空时沿用规则渠道");

        sample("cpu_usage", 80);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();
        assertEquals("resolved", events.added.get(events.added.size() - 1).state());

        clock.addAndGet(10 * 60_000);
        evaluator.evaluateOnce();
        long reminders = notified.stream().filter(e -> e.message().startsWith("[告警升级]")
                || e.message().startsWith("[重复提醒]")).count();
        assertEquals(1, reminders, "恢复后不再重复提醒");
    }

    @Test
    void inhibitSuppressesTargetNotificationAndResumesWhenSourceResolves() {
        InhibitStore inhibit = new InhibitStore(new com.inspur.beichen.configdoc.ConfigDocumentStore(
                com.inspur.beichen.TestDb.newJdbc()));
        inhibit.save(List.of(new InhibitRule(
                new MatchSet(Map.of("name", "CPU 高"), Map.of()),
                new MatchSet(Map.of("name", "磁盘高"), Map.of()),
                List.of("host"))));
        evaluator.setInhibitStore(inhibit);

        AlertRule sourceRule = rules.create(AlertRule.builder().id("r-src").name("CPU 高")
                .metric("cpu_usage").operator(">").threshold(90).forDuration("0s")
                .severity("critical").scope("all").enabled(true).notify(List.of("webhook")).build());
        AlertRule targetRule = rules.create(AlertRule.builder().id("r-tgt").name("磁盘高")
                .metric("disk_usage").operator(">").threshold(90).forDuration("0s")
                .severity("warning").scope("all").enabled(true).notify(List.of("webhook")).build());
        vm.samples.put("cpu_usage", List.of(new Series(new LinkedHashMap<>(), List.of(new Point(clock.get(), 95)))));
        vm.samples.put("disk_usage", List.of(new Series(new LinkedHashMap<>(), List.of(new Point(clock.get(), 95)))));

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        evaluator.evaluateOnce();

        assertEquals(2, events.added.size());
        AlertEvent target = events.added.stream().filter(e -> e.ruleName().equals("磁盘高")).findFirst()
                .orElseThrow();
        assertTrue(target.isSuppressed());
        assertEquals("CPU 高", target.suppressedBy());
        assertEquals(1, notified.size(), "被抑制告警不通知");
        assertEquals("CPU 高", notified.get(0).ruleName());

        vm.samples.put("cpu_usage", List.of(new Series(new LinkedHashMap<>(), List.of(new Point(clock.get(), 80)))));
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();

        assertEquals(3, notified.size(), "源告警恢复后补发被抑制告警通知");
        assertEquals("磁盘高", notified.get(2).ruleName());
    }

    @Test
    void inhibitRequiresEqualLabels() {
        InhibitStore inhibit = new InhibitStore(new com.inspur.beichen.configdoc.ConfigDocumentStore(
                com.inspur.beichen.TestDb.newJdbc()));
        inhibit.save(List.of(new InhibitRule(
                new MatchSet(Map.of("name", "CPU 高"), Map.of()),
                new MatchSet(Map.of("name", "磁盘高"), Map.of()),
                List.of("instance"))));
        evaluator.setInhibitStore(inhibit);

        rules.create(AlertRule.builder().id("r-src").name("CPU 高").metric("cpu_usage").operator(">")
                .threshold(90).forDuration("0s").severity("critical").scope("all").enabled(true)
                .notify(List.of("webhook")).build());
        rules.create(AlertRule.builder().id("r-tgt").name("磁盘高").metric("disk_usage").operator(">")
                .threshold(90).forDuration("0s").severity("warning").scope("all").enabled(true)
                .notify(List.of("webhook")).build());
        vm.samples.put("cpu_usage", List.of(new Series(
                new LinkedHashMap<>(Map.of("instance", "a")), List.of(new Point(clock.get(), 95)))));
        vm.samples.put("disk_usage", List.of(new Series(
                new LinkedHashMap<>(Map.of("instance", "b")), List.of(new Point(clock.get(), 95)))));

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        evaluator.evaluateOnce();

        assertEquals(2, notified.size(), "instance 不同不抑制");
        assertTrue(events.added.stream().noneMatch(AlertEvent::isSuppressed));
    }

    @Test
    void maintenanceWindowSuppressesNotificationsButStillRecordsEvents() {
        createRule(AlertRule.builder());
        MaintenanceStore maintenance = new MaintenanceStore(
                new com.inspur.beichen.configdoc.ConfigDocumentStore(
                        com.inspur.beichen.TestDb.newJdbc()));
        maintenance.set(new MaintenanceWindow(true, clock.get(), clock.get() + 10 * 60_000, "割接"));
        evaluator.setMaintenanceStore(maintenance);

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);

        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        assertEquals(1, events.added.size(), "维护窗口内事件仍然记录");
        assertEquals("firing", events.added.get(0).state());
        assertEquals(0, notified.size(), "维护窗口内不发送通知");

        clock.addAndGet(10 * 60_000);
        sample("cpu_usage", 80);
        evaluator.evaluateOnce();

        assertEquals(2, events.added.size());
        assertEquals("resolved", events.added.get(1).state());
        assertEquals(1, notified.size(), "窗口结束后恢复通知正常发送");
        assertEquals("resolved", notified.get(0).state());
    }

    @Test
    void disabledMaintenanceWindowDoesNotSuppress() {
        createRule(AlertRule.builder());
        MaintenanceStore maintenance = new MaintenanceStore(
                new com.inspur.beichen.configdoc.ConfigDocumentStore(
                        com.inspur.beichen.TestDb.newJdbc()));
        maintenance.set(new MaintenanceWindow(false, clock.get(), clock.get() + 10 * 60_000, ""));
        evaluator.setMaintenanceStore(maintenance);

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        assertEquals(1, notified.size());
        assertEquals("firing", notified.get(0).state());
    }

    @Test
    void disabledEscalationSendsNothing() {
        createRule(AlertRule.builder()
                .escalation(new Escalation(false, 0, "critical", 1, List.of("webhook"))));
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        clock.addAndGet(10 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(0, notified.size());
    }

    @Test
    void closingDeletedRuleKeepsNotificationChannels() {
        AlertRule rule = createRule(AlertRule.builder().notify(List.of("webhook")));
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        rules.delete(rule.id());
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();

        assertEquals(1, notified.size());
        assertEquals("resolved", notified.get(0).state());
        assertEquals(List.of("webhook"), notified.get(0).notifyChannels(),
                "规则删除后的关闭事件仍需按原渠道通知");
    }

    @Test
    void notifiesListenerForFiringAndResolvedEvents() {
        createRule(AlertRule.builder());
        List<AlertEvent> notified = new ArrayList<>();
        evaluator.setEventListener(notified::add);

        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();
        assertEquals(1, notified.size());
        assertEquals("firing", notified.get(0).state());
        assertEquals("n1", notified.get(0).node());

        sample("cpu_usage", 80);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();
        assertEquals(2, notified.size());
        assertEquals("resolved", notified.get(1).state());
    }

    @Test
    void groupingBatchesFiringNotificationsAfterGroupWait() {
        GroupingStore grouping = new GroupingStore(new ConfigDocumentStore(TestDb.newJdbc()));
        grouping.save(new GroupingConfig(true, List.of("name"), "10s", "1m",
                true, List.of("rule", "severity"), "10m", 5));
        evaluator.setGroupingStore(grouping);
        List<AlertEvent> notified = new ArrayList<>();
        List<List<AlertEvent>> batches = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        evaluator.setGroupListener(batches::add);
        registerNode("n2", "prod", "10.0.0.2");

        createRule(AlertRule.builder());
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        assertEquals(2, evaluator.evaluateOnce(), "两节点同时触发，各自入库");
        assertEquals(2, events.added.size());
        assertTrue(batches.isEmpty());
        assertTrue(notified.isEmpty(), "分组开启时 firing 不逐条通知");

        clock.addAndGet(10_000);
        evaluator.evaluateOnce();
        assertEquals(1, batches.size());
        assertEquals(2, batches.get(0).size());
        assertTrue(batches.get(0).stream().allMatch(e -> "firing".equals(e.state())));
    }

    @Test
    void groupingAlsoBatchesResolvedNotifications() {
        GroupingStore grouping = new GroupingStore(new ConfigDocumentStore(TestDb.newJdbc()));
        grouping.save(new GroupingConfig(true, List.of("name"), "10s", "1m",
                true, List.of("rule", "severity"), "10m", 5));
        evaluator.setGroupingStore(grouping);
        List<AlertEvent> notified = new ArrayList<>();
        List<List<AlertEvent>> batches = new ArrayList<>();
        evaluator.setEventListener(notified::add);
        evaluator.setGroupListener(batches::add);
        registerNode("n1", "prod", "10.0.0.1");

        createRule(AlertRule.builder());
        sample("cpu_usage", 95);
        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();
        clock.addAndGet(10_000);
        evaluator.evaluateOnce();
        assertEquals(1, batches.size(), "firing 先进入分组");
        batches.clear();

        sample("cpu_usage", 10);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();
        assertTrue(notified.isEmpty(), "恢复通知同样进入分组器");
        clock.addAndGet(10_000);
        evaluator.evaluateOnce();

        assertEquals(1, batches.size());
        assertEquals("resolved", batches.get(0).get(0).state());
    }

    @Test
    void restoresActiveFiringStateWithoutDuplicateOnRestart() {
        AlertRule rule = createRule(AlertRule.builder());
        long startedAt = clock.get() - 10 * 60_000;
        events.active.add(AlertEvent.builder().ruleId(rule.id()).ruleName(rule.name())
                .node("n1").instance("").metric("cpu_usage").operator(">").threshold(90)
                .severity("warning").state(AlertEvent.STATE_FIRING).value(95)
                .startsAt(startedAt).message("CPU 高").build());

        AlertEvaluator restarted = new AlertEvaluator(rules, nodes, vm, events, clock::get);
        sample("cpu_usage", 95);
        assertEquals(0, restarted.evaluateOnce(), "重启后不应重复触发 firing 事件");
        assertTrue(events.added.isEmpty());

        sample("cpu_usage", 80);
        clock.addAndGet(60_000);
        assertEquals(1, restarted.evaluateOnce(), "条件消失后应正常恢复");
        AlertEvent resolved = events.added.get(0);
        assertEquals(AlertEvent.STATE_RESOLVED, resolved.state());
        assertEquals(clock.get(), resolved.endsAt());
    }

    @Test
    void restoresFiringIndexForInhibitionAfterRestart() {
        InhibitStore inhibit = new InhibitStore(new com.inspur.beichen.configdoc.ConfigDocumentStore(
                com.inspur.beichen.TestDb.newJdbc()));
        inhibit.save(List.of(new InhibitRule(
                new MatchSet(Map.of("name", "CPU 高"), Map.of()),
                new MatchSet(Map.of("name", "磁盘高"), Map.of()),
                List.of("host"))));
        events.active.add(AlertEvent.builder().ruleId("r-src").ruleName("CPU 高")
                .node("n1").instance("").metric("cpu_usage").operator(">").threshold(90)
                .severity("critical").state(AlertEvent.STATE_FIRING).value(95)
                .startsAt(clock.get() - 60_000).message("CPU 高").build());

        AlertEvaluator restarted = new AlertEvaluator(rules, nodes, vm, events, clock::get);
        restarted.setInhibitStore(inhibit);
        rules.create(AlertRule.builder().id("r-src").name("CPU 高").metric("cpu_usage")
                .operator(">").threshold(90).forDuration("0s").severity("critical")
                .scope("all").enabled(true).notify(List.of("webhook")).build());
        rules.create(AlertRule.builder().id("r-tgt").name("磁盘高").metric("disk_usage")
                .operator(">").threshold(90).forDuration("0s").severity("warning")
                .scope("all").enabled(true).notify(List.of("webhook")).build());
        sample("cpu_usage", 95);
        sample("disk_usage", 95);
        List<AlertEvent> notified = new ArrayList<>();
        restarted.setEventListener(notified::add);

        restarted.evaluateOnce();

        AlertEvent target = events.added.get(0);
        assertTrue(target.isSuppressed(), "重启恢复的源告警仍应抑制目标告警");
        assertEquals("CPU 高", target.suppressedBy());
        assertTrue(notified.isEmpty());
    }

    @Test
    void reportsActiveCountsAndNotifiesEvalObserver() {
        createRule(AlertRule.builder());
        sample("cpu_usage", 95);
        AtomicInteger evals = new AtomicInteger();
        evaluator.setEvalObserver(evals::incrementAndGet);

        evaluator.evaluateOnce();
        clock.addAndGet(5 * 60_000);
        evaluator.evaluateOnce();

        assertArrayEquals(new int[]{1, 0}, evaluator.activeCounts());
        assertEquals(2, evals.get());

        sample("cpu_usage", 80);
        clock.addAndGet(60_000);
        evaluator.evaluateOnce();

        assertArrayEquals(new int[]{0, 0}, evaluator.activeCounts());
        assertEquals(3, evals.get());
    }

    /** 只记录事件，不写时序库。 */
    static class RecordingStore extends AlertEventStore {
        final List<AlertEvent> added = new ArrayList<>();
        final List<AlertEvent> active = new ArrayList<>();

        RecordingStore() {
            super(new RemoteWriteClient("http://localhost:1", "/write", 1),
                    new VmQueryClient("http://localhost:1", "/query", "/query_range", 1));
        }

        @Override
        public void add(AlertEvent event) {
            added.add(event);
        }

        @Override
        public List<AlertEvent> active() {
            return active;
        }
    }

    static class FakeVm extends VmQueryClient {
        final Map<String, List<Series>> samples = new LinkedHashMap<>();
        final Map<String, List<Series>> lookback = new LinkedHashMap<>();
        List<Series> promql = List.of();
        RuntimeException promqlError;

        FakeVm() {
            super("http://localhost:1", "/api/v1/query", "/api/v1/query_range", 1);
        }

        @Override
        public List<Series> queryInstant(String node, String metric, Map<String, String> labels) {
            return samples.getOrDefault(metric, List.of());
        }

        @Override
        public List<Series> queryExpr(String expr) {
            if (promqlError != null) {
                throw promqlError;
            }
            return promql;
        }

        @Override
        public List<Series> queryLookback(String node, String metric, Map<String, String> labels,
                                          Duration lookback) {
            if (this.lookback.containsKey(metric)) {
                return this.lookback.get(metric);
            }
            return samples.getOrDefault(metric, List.of());
        }
    }

    static class MemoryNodeStore implements NodeStore {
        @Override
        public List<Node> loadAll() {
            return List.of();
        }

        @Override
        public void upsert(Node node) {
        }

        @Override
        public void flushHeartbeats(List<Heartbeat> states) {
        }
    }
}
