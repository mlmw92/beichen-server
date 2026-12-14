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

/** 抑制规则存储：默认空、持久化往返、正则编译与 YAML 命名空间兼容。 */
class InhibitStoreTest {

    private ConfigDocumentStore documents;
    private InhibitStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new InhibitStore(documents);
    }

    @Test
    void missingDocumentIsEmpty() {
        assertTrue(store.list().isEmpty());
    }

    @Test
    void saveAndReloadRoundTrips() {
        InhibitRule rule = new InhibitRule(
                new MatchSet(Map.of("name", "主机离线"), Map.of()),
                new MatchSet(Map.of("severity", "warning"), Map.of("host", "^db-.*$")),
                List.of("host", "instance"));
        store.save(List.of(rule));

        InhibitStore reloaded = new InhibitStore(documents);
        assertEquals(1, reloaded.list().size());
        InhibitRule got = reloaded.list().get(0);
        assertEquals("主机离线", got.source().match().get("name"));
        assertEquals("^db-.*$", got.target().matchRegex().get("host"));
        assertEquals(List.of("host", "instance"), got.equal());
    }

    @Test
    void yamlDocumentUsesGoFieldNamesAndNamespace() {
        InhibitRule rule = new InhibitRule(
                new MatchSet(Map.of("severity", "critical"), Map.of()),
                new MatchSet(Map.of(), Map.of("host", "web-.*")),
                List.of("host"));
        store.save(List.of(rule));

        byte[] raw = new ConfigDocumentPersister(documents, InhibitStore.NAMESPACE,
                null, "yaml").load();
        assertNotNull(raw);
        String yaml = new String(raw, StandardCharsets.UTF_8);
        assertTrue(yaml.contains("matchRegex"), yaml);
        assertTrue(yaml.contains("equal"), yaml);
    }

    @Test
    void invalidRegexConditionIsIgnored() {
        InhibitRule rule = new InhibitRule(
                new MatchSet(Map.of(), Map.of("host", "[")),
                new MatchSet(Map.of("severity", "warning"), Map.of()),
                List.of());
        store.save(List.of(rule));
        InhibitRule got = store.list().get(0);
        // 非法正则被忽略，source 匹配条件为空 → 任意源告警均可匹配
        assertTrue(got.source().compiledRegex().isEmpty());
    }

    @Test
    void matchSetMatchesExactAndRegex() {
        MatchSet set = new MatchSet(Map.of("severity", "warning"),
                Map.of("host", "^db-.*$"));
        assertTrue(set.matches(Map.of("severity", "warning", "host", "db-01")));
        assertFalse(set.matches(Map.of("severity", "critical", "host", "db-01")));
        assertFalse(set.matches(Map.of("severity", "warning", "host", "web-01")));
        assertFalse(set.matches(Map.of("severity", "warning")));
    }
}
