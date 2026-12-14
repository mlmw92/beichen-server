package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 分组配置接口：读默认值、保存热生效与空请求校验。 */
class GroupingControllerTest {

    private GroupingStore store;
    private GroupingController controller;

    @BeforeEach
    void setUp() {
        store = new GroupingStore(new ConfigDocumentStore(TestDb.newJdbc()));
        controller = new GroupingController(store);
    }

    @Test
    void getReturnsNormalizedDefaults() {
        ResponseEntity<?> response = controller.get();
        assertEquals(200, response.getStatusCode().value());
        GroupingConfig cfg = (GroupingConfig) response.getBody();
        assertFalse(cfg.enabled());
        assertEquals(List.of("name"), cfg.groupBy());
    }

    @Test
    void putSavesAndReturnsEffectiveConfig() {
        GroupingConfig cfg = new GroupingConfig(true, List.of("name"), "10s", "2m",
                true, List.of("rule"), "3m", 8);
        ResponseEntity<?> response = controller.put(cfg);
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> body = (java.util.Map<String, Object>) response.getBody();
        assertEquals("ok", body.get("status"), "与 Go 版一致：返回 status + 生效配置");
        assertEquals(cfg, body.get("config"));
        assertTrue(store.get().enabled());
        assertEquals(8, store.get().headCount());
    }

    @Test
    void putRejectsNullBody() {
        assertEquals(400, controller.put(null).getStatusCode().value());
    }
}
