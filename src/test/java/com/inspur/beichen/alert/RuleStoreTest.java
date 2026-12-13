package com.inspur.beichen.alert;

import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规则存储与 Go 版 config_documents 文档兼容（命名空间 alert_rules / alert_rules_seed）。
 */
class RuleStoreTest {

    private final FakeStore rulesDoc = new FakeStore();
    private final FakeStore seedDoc = new FakeStore();
    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);

    private RuleStore newStore() {
        return new RuleStore(
                new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml"),
                clock::get);
    }

    private final RuleStore store = newStore();

    private static AlertRule.Builder threshold(String name) {
        return AlertRule.builder()
                .name(name).severity("warning").metric("cpu_usage")
                .operator(">").threshold(90).forDuration("5m").scope("all").enabled(true);
    }

    @Test
    void freshInstallSeedsRecommendedRules() {
        List<AlertRule> rules = store.list();

        assertEquals(20, rules.size(), "全新安装只播种推荐子集（Go 版 seededTemplateNames 共 20 条），不是全部 65 条模板");
        List<String> names = rules.stream().map(AlertRule::name).toList();
        assertTrue(names.containsAll(List.of("CPU 使用率过高", "主机离线", "MySQL 服务离线", "安全事件")));
        assertTrue(rules.stream().allMatch(r -> r.id().startsWith("r-")));
        assertTrue(rules.stream().allMatch(r -> r.createdAt() == clock.get()));
    }

    @Test
    void existingRulesLoadWithoutReseeding() {
        for (AlertRule r : store.list()) {
            store.delete(r.id());
        }
        clock.incrementAndGet();
        AlertRule mine = store.create(threshold("我的规则").build());

        RuleStore reopened = newStore();
        List<AlertRule> rules = reopened.list();
        assertEquals(1, rules.size(), "播种记录已存在，不再补写内置规则");
        assertEquals(mine.id(), rules.get(0).id());
    }

    @Test
    void createGeneratesIdAndTimestampsNewestFirst() {
        clock.incrementAndGet();
        AlertRule first = store.create(threshold("第一条").build());
        assertEquals("r-" + Long.toString(clock.get(), 36), first.id());
        assertEquals(clock.get(), first.createdAt());
        assertEquals(clock.get(), first.updatedAt());

        clock.incrementAndGet();
        AlertRule second = store.create(threshold("第二条").build());
        assertEquals(second.id(), store.list().get(0).id(), "新建规则排在最前");
    }

    @Test
    void updateKeepsCreatedAtAndSetsUpdatedAt() {
        clock.incrementAndGet();
        AlertRule created = store.create(threshold("原名").build());
        clock.incrementAndGet();

        AlertRule update = AlertRule.builder()
                .id(created.id()).name("改名").severity("critical").metric("mem_used_percent")
                .operator(">").threshold(95).forDuration("10m").scope("all").enabled(true)
                .build();
        store.update(update);

        AlertRule got = store.get(created.id()).orElseThrow();
        assertEquals("改名", got.name());
        assertEquals(created.createdAt(), got.createdAt(), "更新时间不能改写创建时间");
        assertEquals(clock.get(), got.updatedAt());
    }

    @Test
    void updateUnknownRuleThrows() {
        AlertRule ghost = threshold("不存在").id("r-ghost").build();
        assertThrows(RuleStore.NotFoundException.class, () -> store.update(ghost));
    }

    @Test
    void deleteRemovesRuleAndRejectsUnknown() {
        clock.incrementAndGet();
        AlertRule created = store.create(threshold("待删除").build());

        store.delete(created.id());
        assertTrue(store.get(created.id()).isEmpty());
        assertThrows(RuleStore.NotFoundException.class, () -> store.delete(created.id()));
    }

    @Test
    void importMergesByIdPreservingCreatedAt() {
        clock.incrementAndGet();
        AlertRule existing = store.create(threshold("已有").build());
        clock.incrementAndGet();

        AlertRule imported = threshold("导入改名").id(existing.id()).build();
        AlertRule fresh = threshold("新导入").id("r-imported").build();
        RuleStore.ImportResult result = store.importRules(List.of(imported, fresh), false);

        assertEquals(1, result.created());
        assertEquals(1, result.updated());
        assertEquals(existing.createdAt(), store.get(existing.id()).orElseThrow().createdAt());
        assertEquals("导入改名", store.get(existing.id()).orElseThrow().name());
        assertEquals(clock.get(), store.get("r-imported").orElseThrow().createdAt());
    }

    @Test
    void importReplaceClearsExistingRules() {
        AlertRule imported = threshold("仅此一条").id("r-only").build();
        RuleStore.ImportResult result = store.importRules(List.of(imported), true);

        assertEquals(1, result.created());
        assertEquals(1, store.list().size());
        assertEquals("r-only", store.list().get(0).id());
    }

    @Test
    void importRejectsDuplicateIds() {
        AlertRule a = threshold("A").id("r-dup").build();
        AlertRule b = threshold("B").id("r-dup").build();
        assertThrows(IllegalArgumentException.class, () -> store.importRules(List.of(a, b), false));
    }

    @Test
    void importRejectsInvalidRule() {
        AlertRule bad = AlertRule.builder().id("r-bad").name("").severity("warning").build();
        assertThrows(IllegalArgumentException.class, () -> store.importRules(List.of(bad), false));
    }

    @Test
    void persistedYamlUsesGoCompatibleFieldNames() {
        clock.incrementAndGet();
        store.create(threshold("兼容性").templateGroup("主机").build());

        String yaml = ConfigDocumentPersister.asString(
                new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml").load());

        assertNotNull(yaml);
        assertTrue(yaml.contains("templategroup:"), "Go yaml.v3 按全小写字段名读取");
        assertTrue(yaml.contains("createdat:"));
        assertTrue(yaml.contains("updatedat:"));
        assertTrue(yaml.contains("for: \"5m\""));
    }

    @Test
    void readsGoWrittenYaml() {
        String goDoc = """
                - id: r-abc
                  name: Go 规则
                  type: ""
                  metric: cpu_usage
                  operator: ">"
                  threshold: 80
                  for: 5m
                  severity: warning
                  group: ""
                  scope: all
                  nodes: []
                  notify: []
                  enabled: true
                  silenced: false
                  silenceuntil: 0
                  service: ""
                  topology: ""
                  category: ""
                  expr: ""
                  quietperiods: []
                  escalation:
                    enabled: true
                    afterminutes: 10
                    toseverity: critical
                    repeatminutes: 20
                    channels: []
                  templategroup: 主机
                  desc: 来自 Go 版
                  createdat: 1700000000000
                  updatedat: 1700000000000
                """;
        new ConfigDocumentPersister(rulesDoc, RuleStore.NAMESPACE, null, "yaml")
                .save(goDoc.getBytes(StandardCharsets.UTF_8), "go");
        new ConfigDocumentPersister(seedDoc, RuleStore.SEED_NAMESPACE, null, "yaml")
                .save("- CPU 使用率过高\n".getBytes(StandardCharsets.UTF_8), "go");

        AlertRule rule = newStore().get("r-abc").orElseThrow();

        assertEquals("Go 规则", rule.name());
        assertEquals("5m", rule.forDuration());
        assertEquals("主机", rule.templateGroup());
        assertEquals(10, rule.escalation().afterMinutes());
        assertEquals(1700000000000L, rule.createdAt());
    }

    @Test
    void readFailureBlocksWrites() {
        rulesDoc.failLoad = true;
        RuleStore broken = newStore();

        assertTrue(broken.list().isEmpty());
        assertThrows(IllegalStateException.class, () -> broken.create(threshold("x").build()));
    }

    @Test
    void validateAcceptsAllRuleTypes() {
        RuleStore.validate(threshold("阈值").build());
        RuleStore.validate(AlertRule.builder().name("离线").type("node_offline").severity("critical").scope("all").build());
        RuleStore.validate(AlertRule.builder().name("服务").type("service_down").service("mysql").severity("critical").scope("all").build());
        RuleStore.validate(AlertRule.builder().name("切换").type("role_change").service("postgres").severity("warning").scope("all").build());
        RuleStore.validate(AlertRule.builder().name("集群").type("cluster_fault").service("k8s").severity("critical").scope("all").build());
        RuleStore.validate(AlertRule.builder().name("安全").type("security_event").category("fim").severity("warning").scope("all").build());
        RuleStore.validate(AlertRule.builder().name("表达式").type("promql").expr("up == 0").severity("warning").scope("all").build());
    }

    @Test
    void validateRejectsInvalidFields() {
        assertMessage("规则名称不能为空", AlertRule.builder().name(" ").severity("warning").build());
        assertMessage("无效告警级别", AlertRule.builder().name("x").severity("fatal").build());
        assertMessage("阈值规则必须设置指标", AlertRule.builder().name("x").severity("warning").operator(">").build());
        assertMessage("无效运算符", threshold("x").operator("=>").build());
        assertMessage("无效规则类型", AlertRule.builder().name("x").type("bogus").severity("warning").build());
        assertMessage("无效中间件类型", AlertRule.builder().name("x").type("service_down").service("oracle").severity("warning").build());
        assertMessage("无效安全事件类别", AlertRule.builder().name("x").type("security_event").category("bogus").severity("warning").build());
        assertMessage("PromQL 规则必须填写表达式", AlertRule.builder().name("x").type("promql").expr(" ").severity("warning").build());
        assertMessage("无效作用范围", threshold("x").scope("some").build());
        assertMessage("指定主机范围不能为空", threshold("x").scope("specified").build());
        assertMessage("无效持续时间", threshold("x").forDuration("5 minutes").build());
        assertMessage("无效通知渠道", threshold("x").notify(List.of("sms")).build());
        assertMessage("无效静默时间", threshold("x").quietPeriods(List.of(new QuietPeriod(List.of(1), "25:00", "26:00"))).build());
        assertMessage("升级时间不能为负数", threshold("x").escalation(new Escalation(true, -1, "", 0, List.of())).build());
    }

    private static void assertMessage(String expected, AlertRule rule) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RuleStore.validate(rule));
        assertTrue(e.getMessage().contains(expected), "期望包含「" + expected + "」，实际: " + e.getMessage());
    }

    /** 内存实现，模拟 config_documents 的版本续写。 */
    static class FakeStore extends ConfigDocumentStore {
        private String payload;
        private long version;
        boolean failLoad;

        FakeStore() {
            super(null);
        }

        @Override
        public Document load(String namespace) {
            if (failLoad) {
                throw new IllegalStateException("模拟读取失败");
            }
            return payload == null ? null : new Document(payload, version);
        }

        @Override
        public long save(String namespace, String payload, long expectedVersion, String updatedBy) {
            if (expectedVersion != version) {
                throw new VersionConflictException(namespace);
            }
            this.payload = payload;
            return ++version;
        }
    }
}
