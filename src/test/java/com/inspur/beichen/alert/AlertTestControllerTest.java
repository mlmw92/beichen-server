package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** 手动测试告警：写事件、标记 test、按渠道派发并回传事件。 */
class AlertTestControllerTest {

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private AlertEvaluatorTest.RecordingStore events;
    private NotifyStore notifyStore;
    private Notifier notifier;
    private AlertTestController controller;

    @BeforeEach
    void setUp() throws IOException {
        events = new AlertEvaluatorTest.RecordingStore();
        notifyStore = new NotifyStore(new ConfigDocumentStore(TestDb.newJdbc()), new byte[32]);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
        notifyStore.save(cfg, "ops1");
        notifier = new Notifier(notifyStore,
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                (c, s, b) -> {
                }, Runnable::run);
        controller = new AlertTestController(events, notifier, notifyStore);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void testAlertIsStoredMarkedTestAndNotifiedToSelectedChannel() {
        ResponseEntity<?> response = controller.test("webhook");

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(Boolean.TRUE, body.get("ok"));
        AlertEvent event = (AlertEvent) body.get("event");
        assertEquals("test-rule", event.ruleId());
        assertEquals("测试告警", event.ruleName());
        assertEquals("manual", event.node());
        assertEquals("info", event.severity());
        assertTrue(event.isTest());
        assertEquals(List.of("webhook"), event.notifyChannels());
        assertEquals(1, events.added.size());
        assertEquals(event.id(), events.added.get(0).id());
        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).contains("测试告警"), bodies.get(0));
    }

    @Test
    void emptyChannelUsesAllEnabledChannels() {
        controller.test("");

        AlertEvent event = events.added.get(0);
        assertEquals(List.of("webhook"), event.notifyChannels());
        assertEquals(1, bodies.size());
    }

    @Test
    void deliveryFailureReturnsOkFalseWithError() {
        server.stop(0);

        ResponseEntity<?> response = controller.test("webhook");

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(Boolean.FALSE, body.get("ok"));
        assertNotNull(body.get("error"), "发送失败必须如实回传原因");
        assertEquals(1, events.added.size(), "通知失败不影响事件落库");
    }

    @Test
    void unknownChannelDoesNotBlockEventStorage() {
        ResponseEntity<?> response = controller.test("unknown");

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(Boolean.TRUE, body.get("ok"));
        assertEquals(1, events.added.size());
        assertTrue(bodies.isEmpty());
    }
}
