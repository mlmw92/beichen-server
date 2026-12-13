package com.inspur.beichen.configdoc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.TestDb;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class ConfigDocumentPersisterTest {

    private static final byte[] KEY = key();

    @Test
    void readsGoAesGcmEnvelope() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore store = new ConfigDocumentStore(jdbc);
        String payload = """
                {"format":"yaml","encoding":"aes-gcm","nonce":"AAECAwQFBgcICQoL","data":"KWO7fraVo3joe7f+wowKHomj9FGCCGVcYzrvlxina/bfVYPEfDiUEUcbAQ=="}
                """;
        store.save("users", payload, 0, "go");
        ConfigDocumentPersister persister = new ConfigDocumentPersister(store, "users", KEY, "yaml");

        String loaded = ConfigDocumentPersister.asString(persister.load());

        assertEquals("namespace: users\nusers: []\n", loaded);
    }

    @Test
    void savesAesGcmAndRoundTrips() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore store = new ConfigDocumentStore(jdbc);
        ConfigDocumentPersister persister = new ConfigDocumentPersister(store, "users", KEY, "yaml");
        byte[] data = "users:\n- username: admin\n".getBytes(StandardCharsets.UTF_8);

        persister.save(data, "test");

        ConfigDocumentStore.Document doc = store.load("users");
        assertNotNull(doc);
        assertEquals(1, doc.version());
        assertTrue(doc.payload().contains("\"encoding\":\"aes-gcm\""));
        assertEquals("users:\n- username: admin\n", ConfigDocumentPersister.asString(persister.load()));
    }

    @Test
    void fallsBackToBase64WhenNoMasterKey() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore store = new ConfigDocumentStore(jdbc);
        ConfigDocumentPersister persister = new ConfigDocumentPersister(store, "ui", null, "json");
        byte[] data = "{\"name\":\"北辰\"}".getBytes(StandardCharsets.UTF_8);

        persister.save(data, "test");

        assertTrue(store.load("ui").payload().contains("\"encoding\":\"base64\""));
        assertArrayEquals(data, persister.load());
    }

    @Test
    void retriesOnceAfterVersionConflictAndContinues() throws Exception {
        JdbcTemplate jdbc = TestDb.newJdbc();
        ConfigDocumentStore store = new ConfigDocumentStore(jdbc);
        store.save("users", "{\"format\":\"yaml\",\"encoding\":\"base64\",\"data\":\"\"}", 0, "go");
        ConfigDocumentPersister persister = new ConfigDocumentPersister(store, "users", KEY, "yaml");
        persister.load();
        // 另一个进程/工具抢先写入了版本 2
        store.save("users", "{\"format\":\"yaml\",\"encoding\":\"base64\",\"data\":\"\"}", 1, "other");

        persister.save("users: []\n".getBytes(StandardCharsets.UTF_8), "java");

        assertEquals(3, store.load("users").version());
        // 再写一次不应永远冲突
        persister.save("users: []\n".getBytes(StandardCharsets.UTF_8), "java");
        assertEquals(4, store.load("users").version());
    }

    private static byte[] key() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        return key;
    }
}
