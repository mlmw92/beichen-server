package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 维护窗口：默认关闭、持久化往返、活跃区间边界。 */
class MaintenanceStoreTest {

    private ConfigDocumentStore documents;
    private MaintenanceStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new MaintenanceStore(documents);
    }

    @Test
    void missingDocumentIsDisabled() {
        MaintenanceWindow w = store.get();
        assertFalse(w.enabled());
        assertEquals(0, w.start());
        assertEquals(0, w.end());
    }

    @Test
    void saveAndReloadRoundTrips() {
        store.set(new MaintenanceWindow(true, 1_000, 2_000, "数据库割接"));
        MaintenanceStore reloaded = new MaintenanceStore(documents);
        MaintenanceWindow w = reloaded.get();
        assertTrue(w.enabled());
        assertEquals(1_000, w.start());
        assertEquals(2_000, w.end());
        assertEquals("数据库割接", w.reason());
    }

    @Test
    void activeOnlyInsideEnabledWindow() {
        store.set(new MaintenanceWindow(true, 1_000, 2_000, ""));
        assertFalse(store.isActive(999));
        assertTrue(store.isActive(1_000));
        assertTrue(store.isActive(1_500));
        assertTrue(store.isActive(2_000));
        assertFalse(store.isActive(2_001));
    }

    @Test
    void disabledWindowIsNeverActive() {
        store.set(new MaintenanceWindow(false, 1_000, 2_000, ""));
        assertFalse(store.isActive(1_500));
    }
}
