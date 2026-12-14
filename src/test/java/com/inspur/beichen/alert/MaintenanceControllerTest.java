package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;

/** 维护窗口接口：默认值、校验、保存后读取。 */
class MaintenanceControllerTest {

    private MaintenanceStore store;
    private MaintenanceController controller;

    @BeforeEach
    void setUp() {
        store = new MaintenanceStore(new ConfigDocumentStore(TestDb.newJdbc()));
        controller = new MaintenanceController(store);
    }

    @Test
    void getReturnsDefaultDisabledWindow() {
        assertFalse(controller.get().enabled());
    }

    @Test
    void rejectsEnabledWindowWithInvalidRange() {
        assertEquals(400, controller.put(new MaintenanceWindow(true, 2_000, 1_000, "x"))
                .getStatusCode().value());
        assertEquals(400, controller.put(new MaintenanceWindow(true, 0, 1_000, "x"))
                .getStatusCode().value());
        assertEquals(400, controller.put(null).getStatusCode().value());
    }

    @Test
    void savesValidWindowAndReturnsIt() {
        MaintenanceWindow window = new MaintenanceWindow(true, 1_000, 2_000, "割接");
        ResponseEntity<?> response = controller.put(window);
        assertEquals(200, response.getStatusCode().value());
        assertSame(window, response.getBody());
        assertEquals("割接", store.get().reason());
        assertTrue(store.isActive(1_500));
    }

    @Test
    void allowsDisabledWindowWithoutTimes() {
        ResponseEntity<?> response = controller.put(new MaintenanceWindow(false, 0, 0, ""));
        assertEquals(200, response.getStatusCode().value());
        assertFalse(store.get().enabled());
    }
}
