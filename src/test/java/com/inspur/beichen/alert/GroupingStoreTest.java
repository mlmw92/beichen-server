package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 分组配置：默认值、持久化往返、camelCase YAML 与数值归一。 */
class GroupingStoreTest {

    private ConfigDocumentStore documents;
    private GroupingStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new GroupingStore(documents);
    }

    @Test
    void defaultsAreCompleteButDisabled() {
        GroupingConfig cfg = store.get();
        assertFalse(cfg.enabled());
        assertEquals(List.of("name"), cfg.groupBy());
        assertEquals("30s", cfg.groupWait());
        assertEquals("5m", cfg.groupInterval());
        assertTrue(cfg.convergeEnabled());
        assertEquals(List.of("rule", "severity"), cfg.convergeBy());
        assertEquals("10m", cfg.convergeWindow());
        assertEquals(5, cfg.headCount());
    }

    @Test
    void saveAndReloadRoundTrips() {
        GroupingConfig cfg = new GroupingConfig(true, List.of("name", "host"), "10s", "2m",
                false, List.of("rule"), "3m", 8);
        store.save(cfg);
        GroupingStore reloaded = new GroupingStore(documents);
        GroupingConfig got = reloaded.get();
        assertTrue(got.enabled());
        assertEquals(List.of("name", "host"), got.groupBy());
        assertEquals("10s", got.groupWait());
        assertEquals("2m", got.groupInterval());
        assertFalse(got.convergeEnabled());
        assertEquals(List.of("rule"), got.convergeBy());
        assertEquals(8, got.headCount());
    }

    @Test
    void normalizeCapsHeadCountAndFillsBlanks() {
        GroupingConfig cfg = new GroupingConfig(true, List.of(), "", "", null, List.of(), "", 99);
        cfg.normalize();
        assertEquals(List.of("name"), cfg.groupBy());
        assertEquals("30s", cfg.groupWait());
        assertEquals("5m", cfg.groupInterval());
        assertTrue(cfg.convergeEnabled());
        assertEquals(20, cfg.headCount());
    }

    @Test
    void yamlUsesGoFieldNames() {
        store.save(new GroupingConfig(true, List.of("name"), "10s", "2m", true,
                List.of("rule"), "3m", 5));
        byte[] raw = new ConfigDocumentPersister(documents, GroupingStore.NAMESPACE,
                null, "yaml").load();
        assertNotNull(raw);
        String yaml = new String(raw, StandardCharsets.UTF_8);
        assertTrue(yaml.contains("groupWait"), yaml);
        assertTrue(yaml.contains("convergeBy"), yaml);
    }
}
