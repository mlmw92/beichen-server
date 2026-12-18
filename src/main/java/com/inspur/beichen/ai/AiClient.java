package com.inspur.beichen.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容 Chat Completions 客户端：使用 JDK HttpClient 调用
 * {@code <baseUrl>/chat/completions}，不依赖第三方 SDK。
 */
public class AiClient {

    /** JSON 编解码器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /**
     * 模型回复结果。
     *
     * @param content     回复正文
     * @param model       实际模型标识
     * @param totalTokens 本次调用消耗 tokens
     * @param elapsedMs   耗时（毫秒）
     */
    public record ChatResult(String content, String model, int totalTokens, long elapsedMs) {
    }

    /**
     * 发送一次对话补全请求。
     *
     * @param cfg         模型配置（端点、模型、Key、超时）
     * @param messages    对话消息列表
     * @param maxTokens   最大输出 tokens
     * @param temperature 采样温度
     * @return 解析后的回复
     */
    public ChatResult chat(AiConfig cfg, List<ChatMessage> messages, int maxTokens, double temperature) {
        if (cfg == null || cfg.baseUrl == null || cfg.baseUrl.isBlank()) {
            throw new AiException("AI 端点地址未配置");
        }
        String url = cfg.baseUrl.endsWith("/chat/completions")
                ? cfg.baseUrl : cfg.baseUrl + "/chat/completions";
        int timeoutSec = Math.max(5, cfg.timeoutSeconds);
        long start = System.currentTimeMillis();
        try {
            List<Map<String, String>> msgNodes = new ArrayList<>();
            for (ChatMessage m : messages) {
                Map<String, String> node = new LinkedHashMap<>();
                node.put("role", m.role());
                node.put("content", m.content());
                msgNodes.add(node);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", cfg.model);
            body.put("messages", msgNodes);
            body.put("temperature", temperature);
            body.put("max_tokens", maxTokens);
            body.put("stream", false);
            byte[] payload = OM.writeValueAsBytes(body);

            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(Math.min(10, timeoutSec)))
                    .build();
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            if (cfg.apiKey != null && !cfg.apiKey.isBlank()) {
                rb.header("Authorization", "Bearer " + cfg.apiKey);
            }
            HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String detail = upstreamError(resp.body());
                throw new AiException("AI 端点返回 " + resp.statusCode() + "（" + url + "）"
                        + (detail.isEmpty() ? "" : "：" + detail));
            }
            JsonNode root;
            try {
                root = OM.readTree(resp.body());
            } catch (Exception e) {
                throw new AiException("AI 响应不是合法 JSON（" + url + "）");
            }
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new AiException("AI 响应缺少 choices 字段（" + url + "）");
            }
            JsonNode message = choices.get(0).path("message");
            String content = message.path("content").asText("");
            if (content == null || content.isBlank()) {
                throw new AiException("AI 模型返回空内容（" + url + "）");
            }
            String model = root.path("model").asText("");
            if (model.isBlank()) {
                model = cfg.model;
            }
            int totalTokens = root.path("usage").path("total_tokens").asInt(0);
            return new ChatResult(content.trim(), model, totalTokens, System.currentTimeMillis() - start);
        } catch (AiException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            throw new AiException("AI 请求超时（" + timeoutSec + " 秒）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("AI 请求被中断");
        } catch (Exception e) {
            throw new AiException("AI 请求失败：" + e.getMessage(), e);
        }
    }

    /** 从上游错误响应中提取简短原因，去掉换行并截断，避免把整页错误塞给前端。 */
    private static String upstreamError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = OM.readTree(body);
            String msg = root.path("error").path("message").asText("");
            if (msg.isBlank()) {
                msg = root.path("message").asText("");
            }
            if (!msg.isBlank()) {
                return truncate(msg, 200);
            }
        } catch (Exception ignored) {
            // 非 JSON 错误响应，退回截断原文
        }
        return truncate(body.replaceAll("\\s+", " ").trim(), 200);
    }

    /** 截断过长文本并追加省略号。 */
    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
