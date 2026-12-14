package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 事件管道接口：空配置、校验保存、保存前预览与样例事件。 */
class PipelineControllerTest {

    private PipelineStore store;
    private PipelineController controller;

    @BeforeEach
    void setUp() {
        store = new PipelineStore(new ConfigDocumentStore(TestDb.newJdbc()));
        controller = new PipelineController(store);
    }

    @Test
    void getReturnsEmptyConfig() {
        ResponseEntity<?> response = controller.get();
        assertEquals(200, response.getStatusCode().value());
        PipelineConfig cfg = (PipelineConfig) response.getBody();
        assertNotNull(cfg);
        assertTrue(cfg.relabels.isEmpty());
        assertTrue(cfg.enrich.isEmpty());
        assertTrue(cfg.templates.isEmpty());
    }

    @Test
    void putValidatesAndSaves() {
        PipelineConfig cfg = new PipelineConfig();
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "ops";
        cfg.enrich.add(enrich);

        ResponseEntity<?> response = controller.put(cfg);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("ops", store.get().enrich.get(0).getValue());
    }

    @Test
    void putRejectsInvalidConfig() {
        PipelineConfig cfg = new PipelineConfig();
        RelabelRule relabel = new RelabelRule();
        relabel.op = "noop";
        cfg.relabels.add(relabel);

        ResponseEntity<?> response = controller.put(cfg);
        assertEquals(400, response.getStatusCode().value());
        assertTrue(store.get().relabels.isEmpty());
    }

    @Test
    void previewUsesProvidedConfigWithoutSaving() {
        PipelineConfig cfg = new PipelineConfig();
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "ops";
        cfg.enrich.add(enrich);
        TemplateRule template = new TemplateRule();
        template.name = "邮件模板";
        template.channel = "email";
        template.template = "邮件 {{.RuleName}} {{index .Labels \"team\"}}";
        cfg.templates.add(template);

        PipelinePreviewRequest req = new PipelinePreviewRequest();
        req.config = cfg;
        req.channel = "email";
        req.event = AlertEvent.builder().id("e1").ruleId("r1").ruleName("CPU 高")
                .node("web-01").severity("warning").state("firing").message("原始描述")
                .startsAt(1_700_000_000_000L).labels(Map.of("env", "prod")).build();

        ResponseEntity<?> response = controller.preview(req);
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("ops", ((Map<?, ?>) body.get("labels")).get("team"));
        assertEquals("邮件 CPU 高 ops", body.get("message"));
        assertEquals("原始描述", body.get("originalMessage"));
        assertTrue(store.get().enrich.isEmpty(), "预览不得修改线上配置");
    }

    @Test
    void previewUsesSampleEventWhenOmitted() {
        ResponseEntity<?> response = controller.preview(new PipelinePreviewRequest());
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertNotNull(body.get("event"));
        assertNotNull(body.get("labels"));
        assertNotNull(body.get("message"));
        assertEquals(body.get("message"), body.get("originalMessage"));
    }
}
