package com.inspur.beichen.ai;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** AI 模型配置存储：默认关闭、校验、密钥只写不读与 Go 版文档兼容。 */
class AiSettingsStoreTest {

    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private ConfigDocumentStore documents;
    private AiSettingsStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new AiSettingsStore(documents, KEY);
    }

    private static AiConfig config(boolean enabled, String baseUrl, String model, String apiKey) {
        AiConfig c = new AiConfig();
        c.enabled = enabled;
        c.baseUrl = baseUrl;
        c.model = model;
        c.apiKey = apiKey;
        c.timeoutSeconds = 30;
        c.maxTokens = 2048;
        c.temperature = 0.3;
        return c;
    }

    @Test
    void defaultsWhenDocumentMissing() {
        AiConfig cfg = store.get();
        assertFalse(cfg.enabled);
        assertEquals("", cfg.baseUrl);
        assertEquals("", cfg.model);
        assertEquals("", cfg.apiKey);
        assertEquals(60, cfg.timeoutSeconds);
        assertEquals(1024, cfg.maxTokens);
        assertEquals(0.2, cfg.temperature, 1e-9);
        assertFalse(store.ready());
        assertFalse(store.hasApiKey());
    }

    @Test
    void savesEncryptedDocumentAndMasksKeyOnRead() {
        AiConfig saved = store.save(config(true, " https://api.example.com/v1/ ", "deepseek-chat", "sk-secret"));
        assertEquals("https://api.example.com/v1", saved.baseUrl, "端点尾斜杠应去掉");
        assertTrue(store.ready());
        assertTrue(store.hasApiKey());

        ConfigDocumentStore.Document doc = documents.load(AiSettingsStore.NAMESPACE);
        assertNotNull(doc);
        assertTrue(doc.payload().contains("\"encoding\":\"aes-gcm\""), "含密钥的配置应加密保存");
        assertFalse(doc.payload().contains("sk-secret"), "明文密钥不应出现在存储中");

        AiSettingsStore reloaded = new AiSettingsStore(documents, KEY);
        AiConfig cfg = reloaded.get();
        assertTrue(cfg.enabled);
        assertEquals("https://api.example.com/v1", cfg.baseUrl);
        assertEquals("deepseek-chat", cfg.model);
        assertEquals("sk-secret", cfg.apiKey);

        Map<String, Object> view = reloaded.publicView();
        @SuppressWarnings("unchecked")
        Map<String, Object> masked = (Map<String, Object>) view.get("config");
        assertEquals("", masked.get("apiKey"), "接口返回的 apiKey 必须脱敏");
        assertEquals(true, view.get("hasApiKey"));
        assertEquals(true, view.get("ready"));
    }

    @Test
    void blankApiKeyOnSaveKeepsExistingKey() {
        store.save(config(true, "https://api.example.com/v1", "m1", "sk-old"));
        store.save(config(true, "https://api.example.com/v1", "m2", ""));
        AiSettingsStore reloaded = new AiSettingsStore(documents, KEY);
        assertEquals("m2", reloaded.get().model);
        assertEquals("sk-old", reloaded.get().apiKey, "留空表示沿用已保存的 Key");
    }

    @Test
    void rejectsInvalidConfig() {
        assertThrows(IllegalArgumentException.class,
                () -> store.save(config(true, "", "m1", "")), "启用时必须填端点");
        assertThrows(IllegalArgumentException.class,
                () -> store.save(config(true, "ftp://bad", "m1", "")), "端点必须是 http(s)");
        assertThrows(IllegalArgumentException.class,
                () -> store.save(config(true, "https://api.example.com/v1", "", "")), "启用时必须填模型");
        AiConfig badTimeout = config(true, "https://api.example.com/v1", "m1", "");
        badTimeout.timeoutSeconds = 1;
        assertThrows(IllegalArgumentException.class, () -> store.save(badTimeout));
        AiConfig badTemp = config(true, "https://api.example.com/v1", "m1", "");
        badTemp.temperature = 5;
        assertThrows(IllegalArgumentException.class, () -> store.save(badTemp));
    }

    @Test
    void readsGoStyleSnakeCaseYaml() {
        String yaml = "enabled: true\n"
                + "base_url: https://api.example.com/v1\n"
                + "model: qwen-plus\n"
                + "api_key: sk-go\n"
                + "timeout_seconds: 45\n"
                + "max_tokens: 2048\n"
                + "temperature: 0.1\n"
                + "allow_sensitive: true\n"
                + "tool_mode: json\n"
                + "auto_investigate: true\n";
        new ConfigDocumentPersister(documents, AiSettingsStore.NAMESPACE, KEY, "yaml")
                .save(yaml.getBytes(StandardCharsets.UTF_8), "go");

        AiSettingsStore loaded = new AiSettingsStore(documents, KEY);
        AiConfig cfg = loaded.get();
        assertTrue(cfg.enabled);
        assertEquals("https://api.example.com/v1", cfg.baseUrl);
        assertEquals("qwen-plus", cfg.model);
        assertEquals("sk-go", cfg.apiKey);
        assertEquals(45, cfg.timeoutSeconds);
        assertEquals(2048, cfg.maxTokens);
        assertEquals(0.1, cfg.temperature, 1e-9);
        assertTrue(cfg.allowSensitive);
        assertEquals("json", cfg.toolMode);
        assertTrue(cfg.autoInvestigate);
    }
}
