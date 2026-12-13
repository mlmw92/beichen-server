package com.inspur.beichen.ws;

import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WsSupportTest {

    @Test
    void sameOriginRequiresHostMatch() {
        assertTrue(MetricsWsHandler.sameOrigin(null, "example.com:8080"));
        assertTrue(MetricsWsHandler.sameOrigin("http://example.com:8080", "example.com:8080"));
        assertFalse(MetricsWsHandler.sameOrigin("http://evil.com", "example.com:8080"));
    }

    @Test
    void buildsMetricsPayload() {
        Map<String, Object> payload = MetricsWsHandler.payload("h1", List.of(
                new Series(Map.of("node", "h1", "__name__", "cpu_usage"),
                        List.of(new Point(1734000000000L, 12.5)))));
        assertEquals("metrics", payload.get("type"));
        assertEquals("h1", payload.get("node"));
        List<?> data = (List<?>) payload.get("data");
        assertEquals(1, data.size());
        assertEquals("cpu_usage", ((Map<?, ?>) data.get(0)).get("name"));
        assertEquals(12.5, ((Map<?, ?>) data.get(0)).get("value"));
    }
}
