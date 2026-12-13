package com.inspur.beichen.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.config.LegacyConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VictoriaLogsClientTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private HttpServer server;
    private VictoriaLogsClient client;
    private final AtomicReference<String> lastBody = new AtomicReference<>("");
    private final Map<String, String> responses = new HashMap<>();
    private int status = 200;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = responses.getOrDefault(exchange.getRequestURI().getPath(), "{}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        client = new VictoriaLogsClient(new LegacyConfig.LogVictoriaLogs(
                "http://127.0.0.1:" + server.getAddress().getPort(), 5, 5, 1 << 20, 1 << 20));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void appendDropsReservedFieldsParsedFromLogText() throws Exception {
        responses.put("/insert/jsonline", "");
        LogBatch batch = new LogBatch();
        batch.node = "h1";
        batch.source = "syslog";
        LogLine line = new LogLine();
        line.ts = System.currentTimeMillis();
        line.text = "_stream=evil _stream_id=x node=fake status=500";
        batch.lines = List.of(line);

        LogHit.AppendResult result = client.append(batch);

        assertEquals(1, result.accepted);
        assertEquals(0, result.dropped);
        JsonNode obj = OM.readTree(lastBody.get().trim());
        assertFalse(obj.has("_stream"), "保留字段 _stream 不应写入");
        assertFalse(obj.has("_stream_id"), "保留字段 _stream_id 不应写入");
        assertEquals("h1", obj.get("node").asText());
        assertEquals("500", obj.get("status").asText());
        assertTrue(obj.get("_msg").asText().contains("_stream=evil"));
    }

    @Test
    void fieldNamesFiltersReservedAndInvalidNames() {
        responses.put("/select/logsql/field_names", """
                {"values":[{"value":"status"},{"value":"_msg"},{"value":"node"},{"value":"level"},{"value":"bad name"}]}
                """);

        List<String> names = client.fieldNames("applog");

        assertEquals(List.of("level", "status"), names);
        assertTrue(lastBody.get().contains("applog"), "查询应按来源收窄");
    }

    @Test
    void sourcesFallsBackToFieldValues() {
        responses.put("/select/logsql/stream_field_values", "{\"values\":[]}");
        responses.put("/select/logsql/field_values", "{\"values\":[{\"value\":\"b\"},{\"value\":\"a\"}]}");

        assertEquals(List.of("a", "b"), client.sources());
    }

    @Test
    void backendInfoReportsProbeErrorWhenBackendFails() {
        status = 500;

        Map<String, Object> info = client.backendInfo();

        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) info.get("storage");
        assertTrue(((String) storage.get("probeError")).startsWith("探测外部后端失败"));
        assertEquals(0, storage.get("sources"));
    }

    @Test
    void backendInfoCountsSourcesOnSuccessfulProbe() {
        responses.put("/select/logsql/field_names", "{\"values\":[]}");
        responses.put("/select/logsql/stream_field_values", "{\"values\":[{\"value\":\"a\"},{\"value\":\"b\"}]}");

        Map<String, Object> info = client.backendInfo();

        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) info.get("storage");
        assertEquals("", storage.get("probeError"));
        assertEquals(2, storage.get("sources"));
    }
}
