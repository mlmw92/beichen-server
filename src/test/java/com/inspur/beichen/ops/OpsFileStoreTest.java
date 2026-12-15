package com.inspur.beichen.ops;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/** 文件分发内容存储：摘要、引用、清洗、淘汰保护、重载续号与读取失败禁写。 */
class OpsFileStoreTest {

    private ConfigDocumentStore docs;
    private OpsFileStore store;
    private final AtomicLong now = new AtomicLong(1_000L);

    @BeforeEach
    void setUp() {
        docs = new ConfigDocumentStore(TestDb.newJdbc());
        store = new OpsFileStore(docs, null, now::get);
    }

    @Test
    void saveComputesDigestRefAndSanitizesName() {
        byte[] content = "server {\n  listen 8080;\n}\n".getBytes(StandardCharsets.UTF_8);

        OpsFileRecord rec = store.save("C:\\tmp\\nginx.conf", content, "ops1", ref -> false);

        assertEquals("obf-1", rec.ref());
        assertEquals("nginx.conf", rec.name());
        assertEquals(content.length, rec.size());
        assertEquals(sha256Hex(content), rec.sha256());
        assertEquals(1000L, rec.uploadedAt());
        assertEquals("ops1", rec.uploadedBy());

        OpsFileRecord got = store.get(rec.ref());
        assertNotNull(got);
        assertEquals(rec, got);
        OpsFileStore.Content loaded = store.content(rec.ref());
        assertNotNull(loaded);
        assertArrayEquals(content, loaded.data());
        assertEquals(rec, loaded.record());
    }

    @Test
    void rejectsEmptyAndOversize() {
        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                () -> store.save("empty.conf", new byte[0], "ops1", null));
        assertTrue(empty.getMessage().contains("文件内容为空"));

        IllegalArgumentException over = assertThrows(IllegalArgumentException.class,
                () -> store.save("big.bin", new byte[OpsFileStore.MAX_BYTES + 1], "ops1", null));
        assertTrue(over.getMessage().contains("256 KiB"));
        assertNull(store.get("obf-1"), "被拒绝的上传不应占用引用号");

        OpsFileRecord ok = store.save("max.bin", new byte[OpsFileStore.MAX_BYTES], "ops1", null);
        assertEquals("obf-1", ok.ref());
        assertEquals(OpsFileStore.MAX_BYTES, ok.size());
    }

    @Test
    void listsNewestFirstWithRefTieBreak() {
        store.save("a.conf", "a".getBytes(StandardCharsets.UTF_8), "u", null);
        now.set(2000L);
        store.save("b.conf", "b".getBytes(StandardCharsets.UTF_8), "u", null);
        store.save("c.conf", "c".getBytes(StandardCharsets.UTF_8), "u", null);

        List<OpsFileRecord> list = store.list();
        assertEquals(List.of("obf-3", "obf-2", "obf-1"),
                list.stream().map(OpsFileRecord::ref).toList());
    }

    @Test
    void evictsOldestBeyondLimitButSkipsInUse() {
        Predicate<String> inUse = ref -> "obf-1".equals(ref);
        for (int i = 0; i < OpsFileStore.MAX_FILES; i++) {
            now.set(1_000L + i);
            store.save("f" + i + ".conf", ("content-" + i).getBytes(StandardCharsets.UTF_8), "u", inUse);
        }
        assertEquals(OpsFileStore.MAX_FILES, store.list().size());

        now.set(5_000L);
        OpsFileRecord newest = store.save("new.conf", "new".getBytes(StandardCharsets.UTF_8), "u", inUse);

        assertEquals("obf-101", newest.ref());
        assertEquals(OpsFileStore.MAX_FILES, store.list().size());
        assertNotNull(store.get("obf-1"), "仍被未结束任务引用的文件不得淘汰");
        assertNotNull(store.content("obf-1"));
        assertNull(store.get("obf-2"), "最老的未在用文件应被淘汰");
        assertNull(store.content("obf-2"));
        assertNotNull(store.get("obf-3"));
        assertFalse(docs.exists("ops_file_content:obf-2"), "淘汰后内容文档也应删除");
    }

    @Test
    void reloadsIndexAndContinuesSeqSkippingMissingContent() {
        OpsFileRecord a = store.save("a.conf", "aaa".getBytes(StandardCharsets.UTF_8), "u", null);
        store.save("b.conf", "bbb".getBytes(StandardCharsets.UTF_8), "u", null);
        docs.delete("ops_file_content:" + a.ref());

        OpsFileStore reloaded = new OpsFileStore(docs, null, now::get);

        assertNull(reloaded.loadError());
        assertNull(reloaded.get("obf-1"), "内容缺失的引用不应载入索引");
        assertNotNull(reloaded.get("obf-2"));
        OpsFileRecord c = reloaded.save("c.conf", "ccc".getBytes(StandardCharsets.UTF_8), "u", null);
        assertEquals("obf-3", c.ref(), "序号应从索引续上，不能复用旧引用");
    }

    @Test
    void refusesWriteWhenIndexUnreadable() {
        String bad = "{\"format\":\"xml\",\"encoding\":\"base64\",\"data\":\"\"}";
        docs.save(OpsFileStore.NAMESPACE, bad, 0, "test");

        OpsFileStore broken = new OpsFileStore(docs, null, now::get);

        assertNotNull(broken.loadError());
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> broken.save("a.conf", "x".getBytes(StandardCharsets.UTF_8), "u", null));
        assertTrue(ex.getMessage().contains("拒绝"));
        assertEquals(bad, docs.load(OpsFileStore.NAMESPACE).payload(), "读取失败后不得覆盖原索引");
    }

    @Test
    void sanitizesFileNames() {
        assertEquals("nginx.conf", OpsFileStore.sanitizeFileName("C:\\tmp\\nginx.conf"));
        assertEquals("a.conf", OpsFileStore.sanitizeFileName(" /opt/a.conf "));
        assertEquals("ab.txt", OpsFileStore.sanitizeFileName("a\nb.txt"));
        assertEquals("未命名文件", OpsFileStore.sanitizeFileName(""));
        assertEquals("未命名文件", OpsFileStore.sanitizeFileName(null));
        assertEquals("未命名文件", OpsFileStore.sanitizeFileName("."));
        assertEquals("未命名文件", OpsFileStore.sanitizeFileName(".."));
        assertEquals("未命名文件", OpsFileStore.sanitizeFileName("/"));
        assertEquals(128, OpsFileStore.sanitizeFileName("a".repeat(200)).length());
    }

    @Test
    void encryptsContentWithKeyAndHandlesWrongKey() {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        ConfigDocumentStore db = new ConfigDocumentStore(TestDb.newJdbc());
        OpsFileStore encrypted = new OpsFileStore(db, key, now::get);
        byte[] content = "payload-content-123".getBytes(StandardCharsets.UTF_8);

        OpsFileRecord rec = encrypted.save("app.conf", content, "u", null);

        String raw = db.load("ops_file_content:" + rec.ref()).payload();
        assertTrue(raw.contains("\"encoding\":\"aes-gcm\""));
        assertFalse(raw.contains("payload-content-123"));
        assertArrayEquals(content, encrypted.content(rec.ref()).data());

        OpsFileStore reloaded = new OpsFileStore(db, key, now::get);
        assertArrayEquals(content, reloaded.content(rec.ref()).data());

        byte[] wrong = new byte[32];
        Arrays.fill(wrong, (byte) 9);
        OpsFileStore badKey = new OpsFileStore(db, wrong, now::get);
        assertNull(badKey.content(rec.ref()), "密钥不对时读取内容应返回空");
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
