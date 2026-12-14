package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 抑制规则接口：读取、保存、校验与热生效。 */
class InhibitControllerTest {

    private InhibitStore store;
    private InhibitController controller;

    @BeforeEach
    void setUp() {
        store = new InhibitStore(new ConfigDocumentStore(TestDb.newJdbc()));
        controller = new InhibitController(store);
    }

    @Test
    void getReturnsEmptyListByDefault() {
        ResponseEntity<?> response = controller.get();
        assertEquals(200, response.getStatusCode().value());
        assertTrue(((Map<?, ?>) response.getBody()).get("rules") instanceof List<?> rules
                && rules.isEmpty());
    }

    @Test
    void putSavesAndReturnsCount() {
        InhibitRule rule = new InhibitRule(
                new MatchSet(Map.of("name", "主机离线"), Map.of()),
                new MatchSet(Map.of("severity", "warning"), Map.of()),
                List.of("host"));
        ResponseEntity<?> response = controller.put(List.of(rule));
        assertEquals(200, response.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertEquals(1, body.get("count"));
        assertEquals(1, store.list().size());
        Map<?, ?> got = (Map<?, ?>) controller.get().getBody();
        List<?> rules = (List<?>) got.get("rules");
        assertEquals("主机离线", ((InhibitRule) rules.get(0)).source().match().get("name"));
    }

    @Test
    void putAcceptsEmptyListToClearRules() {
        assertEquals(200, controller.put(List.of()).getStatusCode().value());
        assertTrue(store.list().isEmpty());
    }
}
