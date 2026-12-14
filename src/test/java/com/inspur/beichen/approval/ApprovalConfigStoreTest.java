package com.inspur.beichen.approval;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 审批配置文档：缺省不落库、保存热生效、读取失败可见。 */
class ApprovalConfigStoreTest {

    private static ConfigDocumentPersister persister(ConfigDocumentStore docs) {
        return new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json");
    }

    @Test
    void missingDocumentUsesDefaultWithoutWriting() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        ApprovalConfigStore store = new ApprovalConfigStore(persister(docs));

        assertNull(store.loadError());
        assertFalse(store.get().enabled);
        assertNull(docs.load(ApprovalConfigStore.NAMESPACE), "缺省配置不主动落库");
    }

    @Test
    void setPersistsNormalizedConfigAndReloads() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        ApprovalConfigStore store = new ApprovalConfigStore(persister(docs));
        ApprovalConfig cfg = new ApprovalConfig();
        cfg.enabled = true;
        cfg.requireFor = List.of(" defense ", "defense", "ops:write");
        cfg.ttlMinutes = 5;
        cfg.maxRequests = 50;

        store.set(cfg);

        ApprovalConfigStore reloaded = new ApprovalConfigStore(persister(docs));
        ApprovalConfig got = reloaded.get();
        assertTrue(got.enabled);
        assertEquals(List.of("defense", "ops:write"), got.requireFor);
        assertEquals(5, got.ttlMinutes);
        assertEquals(50, got.maxRequests);
        assertNotSame(got.requireFor, store.get().requireFor, "返回副本，调用方改不到存储");
    }

    @Test
    void corruptDocumentReportsLoadError() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json")
                .save("not-json".getBytes(StandardCharsets.UTF_8), "");

        ApprovalConfigStore store = new ApprovalConfigStore(persister(docs));
        assertNotNull(store.loadError());
        assertFalse(store.get().enabled, "读取失败时仍给默认关闭，但不静默覆盖");
    }
}
