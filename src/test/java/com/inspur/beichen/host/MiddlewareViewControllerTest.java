package com.inspur.beichen.host;

import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MiddlewareViewControllerTest {

    private final FakeStore store = new FakeStore();
    private final MiddlewareViewController controller = new MiddlewareViewController(store);

    @Test
    void returnsAllBuiltinTypesAndLabels() {
        Map<String, Object> body = controller.get();

        @SuppressWarnings("unchecked")
        List<String> available = (List<String>) body.get("available");
        assertEquals(15, available.size());
        assertTrue(available.contains("k8s"));
        @SuppressWarnings("unchecked")
        Map<String, String> labels = (Map<String, String>) body.get("labels");
        assertEquals("Kubernetes", labels.get("k8s"));
        assertNull(body.get("enabled"), "未保存过配置时 enabled 为 null（表示全部展示）");
    }

    @Test
    void saveFiltersUnknownTypesAndRoundTrips() {
        ResponseEntity<?> response = controller.save(Map.of("enabled", List.of("redis", "nope", "mysql")));

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(true, body.get("ok"));
        assertEquals(List.of("redis", "mysql"), body.get("enabled"));

        assertEquals(List.of("redis", "mysql"), controller.get().get("enabled"));
    }

    @Test
    void saveRejectsMissingBody() {
        ResponseEntity<?> response = controller.save(null);

        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    void emptyEnabledListMeansShowAll() {
        controller.save(Map.of("enabled", List.of()));

        assertEquals(List.of(), controller.get().get("enabled"));
    }

    /** 内存实现，模拟 config_documents 的版本续写。 */
    static class FakeStore extends ConfigDocumentStore {
        private String payload;
        private long version;

        FakeStore() {
            super(null);
        }

        @Override
        public Document load(String namespace) {
            return payload == null ? null : new Document(payload, version);
        }

        @Override
        public long save(String namespace, String payload, long expectedVersion, String updatedBy) {
            if (expectedVersion != version) {
                throw new VersionConflictException(namespace);
            }
            this.payload = payload;
            return ++version;
        }
    }
}
