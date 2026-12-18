package com.inspur.beichen.ai;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * AI 助手接口：模型配置（管理员）、连通测试、态势分析与运维问答（登录用户）。
 * 模型调用失败统一返回 502，错误信息不包含 API Key。
 */
@RestController
public class AiController {

    /** AI 服务。 */
    private final AiService service;

    /** 注入 AI 服务。 */
    public AiController(AiService service) {
        this.service = service;
    }

    /** 问答请求体。 */
    public static class ChatRequest {
        /** 用户问题。 */
        public String question;
        /** 历史对话（可选）。 */
        public List<ChatMessage> history;

        /** JSON 反序列化用无参构造器。 */
        public ChatRequest() {
        }

        /** 测试用构造器。 */
        public ChatRequest(String question, List<ChatMessage> history) {
            this.question = question;
            this.history = history;
        }
    }

    /** 读取 AI 配置（API Key 已脱敏）。 */
    @GetMapping("/api/v1/ai/config")
    @RequirePermission("system:config")
    public Map<String, Object> getConfig() {
        return service.configView();
    }

    /** 保存 AI 配置（校验失败返回 400）。 */
    @PutMapping("/api/v1/ai/config")
    @RequirePermission("system:config")
    public ResponseEntity<?> saveConfig(@RequestBody(required = false) AiConfig body) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败"));
        }
        try {
            return ResponseEntity.ok(service.saveConfig(body));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "配置校验未通过: " + e.getMessage()));
        }
    }

    /** 测试已保存配置的连通性。 */
    @PostMapping("/api/v1/ai/config/test")
    @RequirePermission("system:config")
    public ResponseEntity<?> testConfig() {
        try {
            return ResponseEntity.ok(service.testConnection());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (AiException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        }
    }

    /** 生成当前监控态势分析摘要。 */
    @GetMapping("/api/v1/ai/analysis")
    public ResponseEntity<?> analysis(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        try {
            return ResponseEntity.ok(service.analysis(principal));
        } catch (AiException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        }
    }

    /** 运维问答。 */
    @PostMapping("/api/v1/ai/chat")
    public ResponseEntity<?> chat(@RequestBody(required = false) ChatRequest body,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败"));
        }
        try {
            return ResponseEntity.ok(service.chat(principal, body.question, body.history));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (AiException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        }
    }
}
