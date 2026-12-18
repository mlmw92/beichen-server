package com.inspur.beichen.ai;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** AI 服务与接口：配置、连通测试、分析摘要与问答。 */
class AiServiceTest {

    private AiSettingsStore store;
    private FakeClient client;
    private AiContextBuilder context;
    private AiService service;
    private AiController controller;

    static class FakeClient extends AiClient {
        final List<List<ChatMessage>> calls = new ArrayList<>();
        final List<String> lastPrompts = new ArrayList<>();
        AiException fail;
        AiClient.ChatResult next = new AiClient.ChatResult("分析结论", "fake-model", 42, 15);

        @Override
        public ChatResult chat(AiConfig cfg, List<ChatMessage> messages, int maxTokens, double temperature) {
            calls.add(messages);
            lastPrompts.add(messages.get(0).content());
            if (fail != null) throw fail;
            return next;
        }
    }

    @BeforeEach
    void setUp() {
        store = new AiSettingsStore(new ConfigDocumentStore(TestDb.newJdbc()),
                "0123456789abcdef0123456789abcdef".getBytes());
        client = new FakeClient();
        context = mock(AiContextBuilder.class);
        when(context.build(org.mockito.ArgumentMatchers.any())).thenReturn("主机共 1 台，在线 1，离线 0");
        when(context.stats(org.mockito.ArgumentMatchers.any())).thenReturn(Map.of(
                "hosts", Map.of("total", 1, "online", 1, "offline", 0),
                "alerts", Map.of("total", 0, "critical", 0, "warning", 0, "info", 0),
                "dial", Map.of("total", 0, "down", 0)));
        service = new AiService(store, client, context);
        controller = new AiController(service);
    }

    private void enable() {
        AiConfig c = new AiConfig();
        c.enabled = true;
        c.baseUrl = "https://api.example.com/v1";
        c.model = "fake-model";
        c.apiKey = "sk-x";
        store.save(c);
    }

    @Test
    void configEndpointsMaskKeyAndSave() {
        Map<String, Object> view = service.configView();
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) view.get("config");
        assertEquals("", cfg.get("apiKey"));
        assertEquals(false, view.get("hasApiKey"));

        AiConfig input = new AiConfig();
        input.enabled = true;
        input.baseUrl = "https://api.example.com/v1/";
        input.model = "fake-model";
        input.apiKey = "sk-new";
        Map<String, Object> saved = service.saveConfig(input);
        assertEquals("已保存并生效", saved.get("message"));
        assertEquals(true, saved.get("hasApiKey"));
        assertEquals(true, saved.get("ready"));
        @SuppressWarnings("unchecked")
        Map<String, Object> masked = (Map<String, Object>) saved.get("config");
        assertEquals("", masked.get("apiKey"));
    }

    @Test
    void testConnectionReturnsModelTimingTokensAndReply() {
        enable();
        client.next = new AiClient.ChatResult("pong", "fake-model", 5, 12);
        Map<String, Object> res = service.testConnection();
        assertEquals("fake-model", res.get("model"));
        assertEquals(5, res.get("totalTokens"));
        assertEquals("pong", res.get("reply"));
        assertTrue(((Number) res.get("elapsedMs")).longValue() >= 0);
    }

    @Test
    void analysisReturnsDisabledMessageWhenNotConfigured() {
        Map<String, Object> res = service.analysis(AuthPrincipal.superAdmin("admin"));
        assertEquals(false, res.get("enabled"));
        assertEquals(false, res.get("ready"));
        assertTrue(String.valueOf(res.get("message")).contains("未启用"));
        assertTrue(client.calls.isEmpty(), "未启用时不应发起模型调用");
    }

    @Test
    void analysisUsesLiveContextAndReturnsSummary() {
        enable();
        Map<String, Object> res = service.analysis(AuthPrincipal.superAdmin("admin"));
        assertEquals(true, res.get("enabled"));
        assertEquals(true, res.get("ready"));
        assertEquals("分析结论", res.get("summary"));
        assertEquals("fake-model", res.get("model"));
        assertEquals(42, res.get("totalTokens"));
        assertNotNull(res.get("stats"), "分析结果应附带供图表展示的结构化统计");
        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) res.get("stats");
        @SuppressWarnings("unchecked")
        Map<String, Object> hosts = (Map<String, Object>) stats.get("hosts");
        assertEquals(1, hosts.get("total"));
        assertTrue(client.lastPrompts.get(0).contains("主机共 1 台"), "系统提示词应包含实时上下文");
    }

    @Test
    void chatSendsHistoryAndQuestionAndReturnsAnswer() {
        enable();
        client.next = new AiClient.ChatResult("当前有 1 台主机在线", "fake-model", 30, 20);
        Map<String, Object> res = service.chat(AuthPrincipal.superAdmin("admin"), "现在系统怎么样？",
                List.of(new ChatMessage("user", "你好"), new ChatMessage("assistant", "你好，我是运维助手")));
        assertEquals("当前有 1 台主机在线", res.get("answer"));
        assertEquals("fake-model", res.get("model"));
        List<ChatMessage> sent = client.calls.get(0);
        assertTrue(sent.get(0).content().contains("主机共 1 台"));
        assertEquals("user", sent.get(1).role());
        assertEquals("你好", sent.get(1).content());
        assertEquals("assistant", sent.get(2).role());
        assertEquals("现在系统怎么样？", sent.get(sent.size() - 1).content());
    }

    @Test
    void chatRejectsBlankQuestionAndNotConfigured() {
        assertThrows(IllegalArgumentException.class,
                () -> service.chat(AuthPrincipal.superAdmin("admin"), "  ", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.chat(AuthPrincipal.superAdmin("admin"), "你好", List.of()));
    }

    @Test
    void controllerMapsUpstreamErrorTo502WithoutLeakingKey() {
        enable();
        client.fail = new AiException("AI 端点返回 401（https://api.example.com/v1/chat/completions）");
        ResponseEntity<?> r = controller.chat(new AiController.ChatRequest("你好", List.of()),
                AuthPrincipal.superAdmin("admin"));
        assertEquals(502, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) r.getBody();
        assertTrue(String.valueOf(body.get("error")).contains("401"));
        assertFalse(String.valueOf(body.get("error")).contains("sk-x"));
    }

    @Test
    void controllerReturns400WhenNotConfigured() {
        ResponseEntity<?> r = controller.chat(new AiController.ChatRequest("你好", List.of()),
                AuthPrincipal.superAdmin("admin"));
        assertEquals(400, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) r.getBody();
        assertTrue(String.valueOf(body.get("error")).contains("配置"));
    }

    @Test
    void testConnectionExplainsDisabledSwitchWhenConfigNotEnabled() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.testConnection());
        assertTrue(e.getMessage().contains("启用"), "应明确提示未打开启用开关: " + e.getMessage());
        assertTrue(e.getMessage().contains("保存"), "应提示保存后生效: " + e.getMessage());
        assertTrue(client.calls.isEmpty(), "未启用时不应发起模型调用");
    }
}
