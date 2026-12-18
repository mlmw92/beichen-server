package com.inspur.beichen.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** OpenAI 兼容客户端：请求拼装、响应解析与错误信息。 */
class AiClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String start(int status, String body, AtomicReference<String> seenPath,
                         AtomicReference<String> seenAuth, AtomicReference<String> seenBody) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            if (seenPath != null) seenPath.set(exchange.getRequestURI().getPath());
            if (seenAuth != null) seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (seenBody != null) seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, data.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private static AiConfig cfg(String baseUrl, String apiKey) {
        AiConfig c = new AiConfig();
        c.enabled = true;
        c.baseUrl = baseUrl;
        c.model = "m1";
        c.apiKey = apiKey;
        c.timeoutSeconds = 5;
        c.maxTokens = 512;
        c.temperature = 0.2;
        return c;
    }

    @Test
    void sendsOpenAiCompatibleRequestAndParsesReply() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        String baseUrl = start(200, "{\"model\":\"m1\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}],"
                + "\"usage\":{\"total_tokens\":12}}", path, auth, body);

        AiClient.ChatResult result = new AiClient().chat(cfg(baseUrl, "sk-test"),
                List.of(new ChatMessage("user", "ping")), 512, 0.2);

        assertEquals("/v1/chat/completions", path.get());
        assertEquals("Bearer sk-test", auth.get());
        assertTrue(body.get().contains("\"model\":\"m1\""));
        assertTrue(body.get().contains("\"max_tokens\":512"));
        assertTrue(body.get().contains("\"temperature\":0.2"));
        assertTrue(body.get().contains("\"stream\":false"));
        assertTrue(body.get().contains("\"content\":\"ping\""));
        assertEquals("pong", result.content());
        assertEquals("m1", result.model());
        assertEquals(12, result.totalTokens());
        assertTrue(result.elapsedMs() >= 0);
    }

    @Test
    void omitsAuthorizationHeaderWhenKeyBlank() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>("unset");
        String baseUrl = start(200, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}", null, auth, null);
        new AiClient().chat(cfg(baseUrl, ""), List.of(new ChatMessage("user", "hi")), 128, 0.2);
        assertNull(auth.get());
    }

    @Test
    void reportsHttpErrorWithoutLeakingKey() throws Exception {
        String baseUrl = start(401, "{\"error\":{\"message\":\"invalid api key\"}}", null, null, null);
        AiException ex = assertThrows(AiException.class, () -> new AiClient()
                .chat(cfg(baseUrl, "sk-top-secret"), List.of(new ChatMessage("user", "hi")), 128, 0.2));
        assertTrue(ex.getMessage().contains("401"), ex.getMessage());
        assertTrue(ex.getMessage().contains("/v1/chat/completions"), ex.getMessage());
        assertFalse(ex.getMessage().contains("sk-top-secret"), "错误信息不得包含 API Key");
    }

    @Test
    void rejectsEmptyReply() throws Exception {
        String baseUrl = start(200, "{\"choices\":[{\"message\":{\"content\":\"\"}}]}", null, null, null);
        AiException ex = assertThrows(AiException.class, () -> new AiClient()
                .chat(cfg(baseUrl, ""), List.of(new ChatMessage("user", "hi")), 128, 0.2));
        assertTrue(ex.getMessage().contains("空"), ex.getMessage());
    }
}
