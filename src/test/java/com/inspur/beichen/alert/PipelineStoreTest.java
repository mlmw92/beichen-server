package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 事件管道：配置校验、持久化、标签变换与按渠道消息模板。 */
class PipelineStoreTest {

    private ConfigDocumentStore documents;
    private PipelineStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new PipelineStore(documents);
    }

    private static AlertEvent event() {
        return AlertEvent.builder().id("e1").ruleId("r1").ruleName("CPU 高").node("web-01")
                .metric("cpu_usage").severity("warning").state("firing")
                .message("原始描述").startsAt(1_700_000_000_000L)
                .labels(Map.of("env", "prod")).build();
    }

    @Test
    void defaultsToEmptyPipeline() {
        PipelineConfig cfg = store.get();
        assertTrue(cfg.relabels.isEmpty());
        assertTrue(cfg.enrich.isEmpty());
        assertTrue(cfg.templates.isEmpty());
        assertEquals(event(), store.apply(event()), "空管道不应复制事件");
        assertEquals("原始描述", store.renderMessage(event(), "email"));
    }

    @Test
    void saveAndReloadRoundTrips() {
        PipelineConfig cfg = new PipelineConfig();
        RelabelRule relabel = new RelabelRule();
        relabel.op = "rename";
        relabel.source = "node";
        relabel.target = "host";
        cfg.relabels.add(relabel);
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "ops";
        enrich.when = new MatchSet(Map.of("severity", "warning"), Map.of());
        cfg.enrich.add(enrich);
        TemplateRule template = new TemplateRule();
        template.name = "webhook 模板";
        template.channel = "webhook";
        template.severity = List.of("warning");
        template.ruleIds = List.of("r1");
        template.when = new MatchSet(Map.of(), Map.of("node", "^web-"));
        template.template = "{{.RuleName}} @{{ts .StartsAt}}";
        cfg.templates.add(template);

        store.save(cfg);
        PipelineConfig got = new PipelineStore(documents).get();

        assertEquals(1, got.relabels.size());
        assertEquals("rename", got.relabels.get(0).op);
        assertEquals("host", got.relabels.get(0).target);
        assertEquals("ops", got.enrich.get(0).value);
        assertEquals("warning", got.enrich.get(0).when.match().get("severity"));
        assertEquals("webhook", got.templates.get(0).channel);
        assertEquals(List.of("r1"), got.templates.get(0).ruleIds);
        assertEquals("^web-", got.templates.get(0).when.matchRegex().get("node"));

        byte[] raw = new ConfigDocumentPersister(documents, PipelineStore.NAMESPACE,
                null, "yaml").load();
        assertNotNull(raw);
        String yaml = new String(raw, StandardCharsets.UTF_8);
        assertTrue(yaml.contains("relabels"), yaml);
        assertTrue(yaml.contains("matchRegex"), yaml);
    }

    @Test
    void invalidConfigIsRejected() {
        PipelineConfig badOp = new PipelineConfig();
        RelabelRule relabel = new RelabelRule();
        relabel.op = "uppercase";
        badOp.relabels.add(relabel);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badOp))
                .getMessage().contains("未知操作"));

        PipelineConfig badRegex = new PipelineConfig();
        relabel = new RelabelRule();
        relabel.op = "replace";
        relabel.source = "node";
        relabel.pattern = "[";
        badRegex.relabels.add(relabel);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badRegex))
                .getMessage().contains("正则"));

        PipelineConfig badTemplate = new PipelineConfig();
        TemplateRule template = new TemplateRule();
        template.template = "   ";
        badTemplate.templates.add(template);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badTemplate))
                .getMessage().contains("template"));

        PipelineConfig badWhen = new PipelineConfig();
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.when = new MatchSet(Map.of(), Map.of("node", "("));
        badWhen.enrich.add(enrich);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badWhen))
                .getMessage().contains("正则"));

        PipelineConfig badExpr = new PipelineConfig();
        TemplateRule exprTemplate = new TemplateRule();
        exprTemplate.template = "{{.RuleName}} {{.NoSuchField}}";
        badExpr.templates.add(exprTemplate);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badExpr))
                .getMessage().contains("不支持的模板表达式"), "非法表达式必须明确拒绝，不能静默渲染为空");

        PipelineConfig badIndex = new PipelineConfig();
        TemplateRule indexTemplate = new TemplateRule();
        indexTemplate.template = "{{index .Labels}}";
        badIndex.templates.add(indexTemplate);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.save(badIndex))
                .getMessage().contains("index 语法"));
    }

    @Test
    void applyRelabelsAndEnrichOnCopy() {
        PipelineConfig cfg = new PipelineConfig();
        RelabelRule rename = new RelabelRule();
        rename.op = "rename";
        rename.source = "node";
        rename.target = "host";
        cfg.relabels.add(rename);
        RelabelRule replace = new RelabelRule();
        replace.op = "replace";
        replace.source = "host";
        replace.pattern = "web-([0-9]+)";
        replace.replace = "node-$1";
        cfg.relabels.add(replace);
        RelabelRule set = new RelabelRule();
        set.op = "set";
        set.target = "owner";
        set.value = "sre";
        set.when = new MatchSet(Map.of("env", "prod"), Map.of());
        cfg.relabels.add(set);
        RelabelRule delete = new RelabelRule();
        delete.op = "delete";
        delete.source = "env";
        cfg.relabels.add(delete);
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "ops";
        enrich.when = new MatchSet(Map.of(), Map.of("host", "node-01"));
        cfg.enrich.add(enrich);
        store.save(cfg);

        AlertEvent original = event();
        AlertEvent applied = store.apply(original);

        assertEquals("node-01", applied.labels().get("host"));
        assertEquals("sre", applied.labels().get("owner"));
        assertEquals("ops", applied.labels().get("team"));
        assertFalse(applied.labels().containsKey("env"));
        assertEquals(Map.of("env", "prod"), original.labels(), "原事件标签不被修改");
        assertEquals("web-01", original.node());
    }

    @Test
    void renderMessagePrefersChannelTemplateAndFallsBack() {
        PipelineConfig cfg = new PipelineConfig();
        TemplateRule generic = new TemplateRule();
        generic.name = "通用";
        generic.template = "通用 {{.RuleName}}";
        cfg.templates.add(generic);
        TemplateRule ding = new TemplateRule();
        ding.name = "钉钉";
        ding.channel = "dingtalk";
        ding.template = "钉钉 {{index .Labels \"team\"}} {{ts .StartsAt}}";
        cfg.templates.add(ding);
        store.save(cfg);

        AlertEvent applied = store.apply(event()).toBuilder()
                .labels(Map.of("env", "prod", "team", "ops")).build();
        assertTrue(store.renderMessage(applied, "dingtalk").startsWith("钉钉 ops 2023-"),
                store.renderMessage(applied, "dingtalk"));
        assertEquals("通用 CPU 高", store.renderMessage(applied, "email"));
        assertEquals("通用 CPU 高", store.renderMessage(
                applied.toBuilder().message("CPU 高/其他渠道").build(), "unknown"));
    }

    @Test
    void previewConfigDoesNotChangeStoredPipeline() {
        PipelineConfig preview = new PipelineConfig();
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "preview";
        preview.enrich.add(enrich);
        PipelineStore memory = PipelineStore.preview(preview);

        assertEquals("preview", memory.apply(event()).labels().get("team"));
        assertTrue(store.get().enrich.isEmpty(), "预览配置不能写入线上");
    }
}
