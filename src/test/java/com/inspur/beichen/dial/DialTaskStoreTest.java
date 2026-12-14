package com.inspur.beichen.dial;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 拨测任务存储：默认值归一化、配置文档 YAML 往返、读取失败禁止覆盖写。 */
class DialTaskStoreTest {

    private JdbcTemplate jdbc;
    private ConfigDocumentStore documents;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        documents = new ConfigDocumentStore(jdbc);
    }

    @Test
    void createAssignsIdAndNormalizesDefaults() {
        DialTaskStore store = new DialTaskStore(documents);

        DialTask created = store.create(new DialTask("", "站点", "http", "example.com",
                0, 0, 0, true, false, "", List.of(), 0, 0));

        assertTrue(created.id().startsWith("dt-"), created.id());
        assertEquals(60, created.interval());
        assertEquals(10, created.timeout());
        assertNotNull(store.get(created.id()));
        assertEquals(1, store.list().size());
    }

    @Test
    void updateAndDeleteReportMissingTask() {
        DialTaskStore store = new DialTaskStore(documents);
        DialTask created = store.create(task("a", "http://127.0.0.1"));
        DialTask updated = new DialTask(created.id(), "改名", "tcp", "127.0.0.1:80",
                30, 5, 2, false, true, "critical", List.of("email"), 15, 3);

        assertTrue(store.update(updated));
        assertEquals("改名", store.get(created.id()).name());
        assertEquals(2, store.get(created.id()).failThreshold());
        assertFalse(store.update(updated.withId("dt-missing")));
        assertTrue(store.delete(created.id()));
        assertFalse(store.delete(created.id()));
        assertNull(store.get(created.id()));
    }

    @Test
    void persistsYamlWithSnakeCaseFieldsAndReloads() {
        DialTaskStore store = new DialTaskStore(documents);
        DialTask created = store.create(new DialTask("", "证书站", "https", "example.com:443",
                30, 5, 2, true, true, "critical", List.of("email", "webhook"), 15, 3));

        String yaml = new String(new ConfigDocumentPersister(documents, "dialtest", null, "yaml").load(),
                StandardCharsets.UTF_8);
        assertTrue(yaml.contains("fail_threshold: 2"), yaml);
        assertTrue(yaml.contains("cert_warn: 15"), yaml);
        assertTrue(yaml.contains("cert_crit: 3"), yaml);
        assertTrue(yaml.contains("public: true"), yaml);

        DialTaskStore reloaded = new DialTaskStore(documents);
        DialTask got = reloaded.get(created.id());
        assertNotNull(got);
        assertEquals("证书站", got.name());
        assertEquals("https", got.type());
        assertEquals(2, got.failThreshold());
        assertTrue(got.isPublic());
        assertEquals("critical", got.severity());
        assertEquals(List.of("email", "webhook"), got.notifyChannels());
        assertEquals(15, got.certWarn());
        assertEquals(3, got.certCrit());
    }

    @Test
    void loadsGoFormattedYamlTasks() {
        String goYaml = """
                - id: dt-go1
                  name: 官网
                  type: https
                  target: example.com
                  interval: 45
                  timeout: 8
                  fail_threshold: 4
                  enabled: true
                  public: true
                  severity: warning
                  notify:
                    - feishu
                  cert_warn: 20
                  cert_crit: 5
                """;
        new ConfigDocumentPersister(documents, "dialtest", null, "yaml")
                .save(goYaml.getBytes(StandardCharsets.UTF_8), "go");

        DialTaskStore store = new DialTaskStore(documents);

        assertNull(store.loadError());
        DialTask task = store.get("dt-go1");
        assertNotNull(task);
        assertEquals("官网", task.name());
        assertEquals("https", task.type());
        assertEquals(45, task.interval());
        assertEquals(4, task.failThreshold());
        assertTrue(task.isPublic());
        assertEquals(List.of("feishu"), task.notifyChannels());
        assertEquals(20, task.certWarn());
        assertEquals(5, task.certCrit());
    }

    @Test
    void loadFailureRefusesPersistToAvoidOverwriting() {
        byte[] broken = "not-json".getBytes(StandardCharsets.UTF_8);
        documents.save("dialtest", new String(broken, StandardCharsets.UTF_8), 0, "test");

        DialTaskStore store = new DialTaskStore(documents);
        assertNotNull(store.loadError());
        store.create(task("新任务", "127.0.0.1:80"));

        ConfigDocumentStore.Document raw = documents.load("dialtest");
        assertEquals("not-json", raw.payload(), "读取失败时不得覆盖库里的原始文档");
        assertEquals(1, raw.version());
    }

    @Test
    void recordsLastResultForLatestApi() {
        DialTaskStore store = new DialTaskStore(documents);
        DialResult result = new DialResult("dt-1", false, 12.5, 0, 0, 0, "连接拒绝");

        store.recordResult(result);

        assertEquals(result, store.lastResults().get("dt-1"));
        assertEquals(Map.of("dt-1", result), store.lastResults());
    }

    private static DialTask task(String name, String target) {
        return new DialTask("", name, "tcp", target, 60, 10, 0, true, false,
                "warning", List.of(), 0, 0);
    }
}
