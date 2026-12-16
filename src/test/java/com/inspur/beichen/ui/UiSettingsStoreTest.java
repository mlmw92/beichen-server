package com.inspur.beichen.ui;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** UI 品牌与模块开关存储：默认值、校验、关闭清单归一化、与 Go 版 YAML 互读。 */
class UiSettingsStoreTest {

    private ConfigDocumentStore documents;
    private UiSettingsStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new UiSettingsStore(documents);
    }

    private static UiConfig config(String name, String logo, String footer, String subtitle, List<String> disabled) {
        UiConfig c = new UiConfig();
        c.name = name;
        c.logo = logo;
        c.footer = footer;
        c.subtitle = subtitle;
        c.disabled = disabled;
        return c;
    }

    @Test
    void defaultsWhenDocumentMissing() {
        UiConfig cfg = store.get();
        assertEquals("北辰", cfg.name);
        assertEquals("", cfg.logo);
        assertEquals("", cfg.footer);
        assertEquals("运维平台", cfg.subtitle);
        assertTrue(cfg.disabled.isEmpty());
    }

    @Test
    void savesAsPlainYamlAndReloads() {
        store.save(config("北辰运维", "https://example.com/logo.png", "<b>页脚</b>", "平台",
                List.of(" logs ", "", "logs", "notify")));

        ConfigDocumentStore.Document doc = documents.load(UiSettingsStore.NAMESPACE);
        assertNotNull(doc, "配置写入 ui 命名空间");
        assertTrue(doc.payload().contains("\"encoding\":\"base64\""), "与 Go 版一致使用明文 YAML");
        assertFalse(doc.payload().contains("aes-gcm"));

        UiSettingsStore reloaded = new UiSettingsStore(documents);
        UiConfig cfg = reloaded.get();
        assertEquals("北辰运维", cfg.name);
        assertEquals("https://example.com/logo.png", cfg.logo);
        assertEquals("<b>页脚</b>", cfg.footer);
        assertEquals("平台", cfg.subtitle);
        assertEquals(List.of("logs", "notify"), cfg.disabled);
    }

    @Test
    void readsGoWrittenYamlAndTreatsMissingDisabledAsEmpty() {
        String yaml = "name: 英招\nlogo: ''\nfooter: ''\nsubtitle: 运维平台\ndisabled:\n  - logs\n";
        new ConfigDocumentPersister(documents, UiSettingsStore.NAMESPACE, null, "yaml")
                .save(yaml.getBytes(StandardCharsets.UTF_8), "go");

        UiSettingsStore loaded = new UiSettingsStore(documents);
        assertEquals("英招", loaded.get().name);
        assertEquals(List.of("logs"), loaded.get().disabled);

        // 旧文档没有 disabled 字段：视为全开
        String legacy = "name: 英招\nlogo: ''\nfooter: ''\nsubtitle: 运维平台\n";
        new ConfigDocumentPersister(documents, UiSettingsStore.NAMESPACE, null, "yaml")
                .save(legacy.getBytes(StandardCharsets.UTF_8), "go");
        UiSettingsStore legacyStore = new UiSettingsStore(documents);
        assertTrue(legacyStore.get().disabled.isEmpty());
    }

    @Test
    void migratesLegacyEncryptedJsonSettingsWhenNewDocumentMissing() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        String legacyJson = "{\"name\":\"旧北辰\",\"logo\":\"https://example.com/a.png\","
                + "\"footer\":\"页脚\",\"subtitle\":\"旧副标题\",\"disabled\":[\"logs\"]}";
        new ConfigDocumentPersister(documents, "ui_settings", key, "json")
                .save(legacyJson.getBytes(StandardCharsets.UTF_8), "system");

        UiSettingsStore migrated = new UiSettingsStore(documents, key);
        assertEquals("旧北辰", migrated.get().name);
        assertEquals("https://example.com/a.png", migrated.get().logo);
        assertEquals("页脚", migrated.get().footer);
        assertEquals("旧副标题", migrated.get().subtitle);
        assertEquals(List.of("logs"), migrated.get().disabled);
        assertNotNull(documents.load(UiSettingsStore.NAMESPACE), "迁移后写入新的 ui 明文 YAML 文档");

        // 已有新文档时不再读取旧配置
        new UiSettingsStore(documents).save(config("新北辰", "", "", "", List.of()));
        UiSettingsStore afterNew = new UiSettingsStore(documents, key);
        assertEquals("新北辰", afterNew.get().name);
        assertTrue(afterNew.get().disabled.isEmpty());
    }

    @Test
    void validatesBrandFields() {
        // 名称留空回退默认
        assertEquals("北辰", store.save(config("   ", "", "", "", null)).name);
        // 名称超长
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> store.save(config("x".repeat(65), "", "", "", null)));
        assertEquals("系统名称过长（上限 64 字符）", e.getMessage());
        // Logo 协议校验
        IllegalArgumentException badLogo = assertThrows(IllegalArgumentException.class,
                () -> store.save(config("北辰", "javascript:alert(1)", "", "", null)));
        assertEquals("Logo 仅支持图片 data URL（data:image/...;base64,）或 http(s) 链接", badLogo.getMessage());
        assertDoesNotThrow(() -> store.save(config("北辰", "data:image/png;base64,AAAA", "", "", null)));
        assertDoesNotThrow(() -> store.save(config("北辰", "http://example.com/a.png", "", "", null)));
        // Logo 过大
        IllegalArgumentException bigLogo = assertThrows(IllegalArgumentException.class,
                () -> store.save(config("北辰", "https://" + "a".repeat(4 * 1024 * 1024), "", "", null)));
        assertEquals("Logo 数据过大（上限 4194304 字节，建议小于 3MB）", bigLogo.getMessage());
        // 页脚与副标题超长
        assertEquals("页脚文本过长（上限 512 字符）", assertThrows(IllegalArgumentException.class,
                () -> store.save(config("北辰", "", "f".repeat(513), "", null))).getMessage());
        assertEquals("侧栏副标题过长（上限 32 字符）", assertThrows(IllegalArgumentException.class,
                () -> store.save(config("北辰", "", "", "s".repeat(33), null))).getMessage());
    }

    @Test
    void rejectsLockedModuleKeys() {
        for (String key : List.of("overview", "alerts", "alerting", "system")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> store.save(config("北辰", "", "", "", new ArrayList<>(List.of(key)))));
            assertEquals("模块 \"" + key + "\" 不允许关闭", e.getMessage());
        }
    }

    @Test
    void disabledLookupReflectsSavedList() {
        assertFalse(store.disabled(""));
        assertFalse(store.disabled("logs"));
        store.save(config("北辰", "", "", "", List.of("logs")));
        assertTrue(store.disabled("logs"));
        assertFalse(store.disabled("notify"));
        assertFalse(store.disabled(""));
    }
}
