package com.inspur.beichen.dashboard;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义仪表盘存储：CRUD 持久化、排序、校验与 Go 版 YAML 文档互读。 */
class DashboardStoreTest {

    private ConfigDocumentStore documents;
    private DashboardStore store;
    private long now;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        now = 1_700_000_000_000L;
        store = newStore();
    }

    private DashboardStore newStore() {
        ConfigDocumentPersister persister = new ConfigDocumentPersister(
                documents, DashboardStore.NAMESPACE, null, "yaml");
        return new DashboardStore(persister, () -> now++);
    }

    private static Dashboard.Panel panel(String title, String metric) {
        Dashboard.Panel p = new Dashboard.Panel();
        p.title = title;
        p.metric = metric;
        p.chartType = "line";
        p.range = "1h";
        p.size = "half";
        return p;
    }

    @Test
    void createsUpdatesDeletesAndPersistsAcrossInstances() {
        Dashboard a = store.create("B-看板", List.of(panel("CPU", "cpu_usage")));
        assertTrue(a.id.startsWith("db-"));
        assertEquals("B-看板", a.name);
        assertEquals(now - 1, a.updated);
        assertEquals(1, a.panels.size());

        Dashboard b = store.create("A-看板", null);
        assertNotNull(b.panels);
        assertTrue(b.panels.isEmpty());

        // 列表按名称排序
        List<Dashboard> listed = store.list();
        assertEquals(List.of("A-看板", "B-看板"), listed.stream().map(d -> d.name).toList());

        // 新实例从配置文档重新加载
        DashboardStore reloaded = newStore();
        assertTrue(reloaded.get(a.id).isPresent());
        assertEquals("B-看板", reloaded.get(a.id).get().name);
        assertEquals("cpu_usage", reloaded.get(a.id).get().panels.get(0).metric);

        // 更新名称与面板
        Dashboard.Panel full = panel("内存", "mem_used_percent");
        full.size = "full";
        full.node = "web-01";
        full.labels = Map.of("job", "app");
        full.step = 60000L;
        store.update(a.id, "B-看板-改", List.of(full));
        Dashboard updated = newStore().get(a.id).orElseThrow();
        assertEquals("B-看板-改", updated.name);
        assertEquals("full", updated.panels.get(0).size);
        assertEquals("web-01", updated.panels.get(0).node);
        assertEquals("app", updated.panels.get(0).labels.get("job"));
        assertEquals(60000L, updated.panels.get(0).step);

        store.delete(b.id);
        assertTrue(newStore().get(b.id).isEmpty());
        assertEquals(1, newStore().list().size());
    }

    @Test
    void validatesNamesAndMissingIds() {
        IllegalArgumentException emptyName = assertThrows(IllegalArgumentException.class,
                () -> store.create("", List.of()));
        assertEquals("看板名称不能为空", emptyName.getMessage());
        assertThrows(IllegalArgumentException.class, () -> store.create("  ", null));

        IllegalArgumentException missingUpdate = assertThrows(IllegalArgumentException.class,
                () -> store.update("db-nope", "x", List.of()));
        assertEquals("看板不存在: db-nope", missingUpdate.getMessage());
        IllegalArgumentException missingDelete = assertThrows(IllegalArgumentException.class,
                () -> store.delete("db-nope"));
        assertEquals("看板不存在: db-nope", missingDelete.getMessage());
    }

    @Test
    void readsGoStyleYamlDocumentAndWritesCompatibleYaml() throws Exception {
        ConfigDocumentPersister persister = new ConfigDocumentPersister(
                documents, DashboardStore.NAMESPACE, null, "yaml");
        String goYaml = """
                dashboards:
                  - id: db-1
                    name: 看板A
                    updated: 123
                    panels:
                      - title: CPU
                        chartType: line
                        metric: cpu_usage
                        node: web-01
                        labels:
                          job: app
                        range: 1h
                        step: 60000
                        size: half
                """;
        persister.save(goYaml.getBytes(StandardCharsets.UTF_8), "go");

        DashboardStore loaded = newStore();
        Dashboard d = loaded.get("db-1").orElseThrow();
        assertEquals("看板A", d.name);
        assertEquals(123L, d.updated);
        Dashboard.Panel p = d.panels.get(0);
        assertEquals("CPU", p.title);
        assertEquals("cpu_usage", p.metric);
        assertEquals("web-01", p.node);
        assertEquals("app", p.labels.get("job"));
        assertEquals(60000L, p.step);

        loaded.create("看板B", List.of(panel("内存", "mem_used_percent")));
        String raw = new String(new ConfigDocumentPersister(
                documents, DashboardStore.NAMESPACE, null, "yaml").load(), StandardCharsets.UTF_8);
        assertTrue(raw.contains("dashboards:"));
        assertTrue(raw.contains("chartType: line"));
        assertFalse(raw.contains("chart_type"), "字段名保持 Go 版 camelCase");
        assertFalse(raw.contains("null"), "空可选字段不落盘");
    }
}
