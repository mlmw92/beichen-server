package com.inspur.beichen.ai;

import com.inspur.beichen.auth.AuthPrincipal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 助手服务：配置视图、连通测试、监控态势分析摘要与运维问答。
 * 所有模型调用都附带当前实时监控摘要，且只发送摘要文本，不发送日志正文。
 */
public class AiService {

    /** 问题最大长度。 */
    public static final int MAX_QUESTION_LEN = 2000;
    /** 历史消息最多保留条数。 */
    public static final int MAX_HISTORY = 10;
    /** 未配置时的统一提示。 */
    public static final String NOT_READY_MESSAGE = "AI 助手未启用：请管理员在「系统设置 → AI 助手」打开「启用」开关并保存";

    /** 配置存储。 */
    private final AiSettingsStore store;
    /** 模型客户端。 */
    private final AiClient client;
    /** 上下文摘要构建器。 */
    private final AiContextBuilder context;

    /** 注入配置、客户端与上下文构建器。 */
    public AiService(AiSettingsStore store, AiClient client, AiContextBuilder context) {
        this.store = store;
        this.client = client;
        this.context = context;
    }

    /** 返回脱敏后的配置视图。 */
    public Map<String, Object> configView() {
        return store.publicView();
    }

    /** 保存配置并返回脱敏视图与提示文案。 */
    public Map<String, Object> saveConfig(AiConfig input) {
        store.save(input);
        Map<String, Object> out = new LinkedHashMap<>(store.publicView());
        out.put("message", "已保存并生效");
        return out;
    }

    /** 用已保存配置发起一次最小模型调用，验证连通性。 */
    public Map<String, Object> testConnection() {
        AiConfig cfg = requireReady();
        List<ChatMessage> messages = List.of(new ChatMessage("user", "请只回复：pong"));
        AiClient.ChatResult result = client.chat(cfg, messages, Math.min(64, cfg.maxTokens), 0.0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", result.model() == null || result.model().isBlank() ? cfg.model : result.model());
        out.put("elapsedMs", result.elapsedMs());
        out.put("totalTokens", result.totalTokens());
        String reply = result.content();
        if (reply != null && reply.length() > 200) {
            reply = reply.substring(0, 200) + "…";
        }
        out.put("reply", reply);
        return out;
    }

    /**
     * 生成当前监控态势分析摘要；未启用时返回可展示的提示而不发起外呼。
     *
     * @param principal 当前登录身份，用于裁剪上下文范围
     */
    public Map<String, Object> analysis(AuthPrincipal principal) {
        AiConfig cfg = store.get();
        if (!isReady(cfg)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", cfg.enabled);
            out.put("ready", false);
            out.put("summary", "");
            out.put("message", NOT_READY_MESSAGE);
            return out;
        }
        String system = systemPrompt(principal);
        List<ChatMessage> messages = List.of(
                new ChatMessage("system", system),
                new ChatMessage("user", "请根据上述实时监控摘要，用 2-4 句话总结当前系统整体状态，"
                        + "并指出最需要优先处理的问题与建议。直接输出分析结论，不要使用 Markdown 标题。"));
        AiClient.ChatResult result = client.chat(cfg, messages, cfg.maxTokens, cfg.temperature);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", true);
        out.put("ready", true);
        out.put("summary", result.content());
        // 结构化态势统计，供前端在分析气泡中渲染主机/告警/拨测图表。
        if (context != null) {
            out.put("stats", context.stats(principal));
        }
        out.put("model", result.model());
        out.put("totalTokens", result.totalTokens());
        out.put("generatedAt", System.currentTimeMillis());
        return out;
    }

    /**
     * 运维问答：携带实时监控摘要与最近若干轮对话。
     *
     * @param principal 当前登录身份
     * @param question  用户问题
     * @param history   历史消息（仅接受 user/assistant 角色）
     */
    public Map<String, Object> chat(AuthPrincipal principal, String question, List<ChatMessage> history) {
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) {
            throw new IllegalArgumentException("请输入问题");
        }
        if (q.length() > MAX_QUESTION_LEN) {
            throw new IllegalArgumentException("问题过长（上限 " + MAX_QUESTION_LEN + " 字符）");
        }
        AiConfig cfg = requireReady();
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("system", systemPrompt(principal)));
        if (history != null) {
            List<ChatMessage> clean = new ArrayList<>();
            for (ChatMessage m : history) {
                if (m == null) continue;
                String role = m.role() == null ? "" : m.role().trim().toLowerCase();
                if (!"user".equals(role) && !"assistant".equals(role)) continue;
                String content = m.content() == null ? "" : m.content().trim();
                if (content.isEmpty()) continue;
                if (content.length() > MAX_QUESTION_LEN) {
                    content = content.substring(0, MAX_QUESTION_LEN);
                }
                clean.add(new ChatMessage(role, content));
            }
            if (clean.size() > MAX_HISTORY) {
                clean = clean.subList(clean.size() - MAX_HISTORY, clean.size());
            }
            messages.addAll(clean);
        }
        messages.add(new ChatMessage("user", q));
        AiClient.ChatResult result = client.chat(cfg, messages, cfg.maxTokens, cfg.temperature);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", result.content());
        out.put("model", result.model());
        out.put("totalTokens", result.totalTokens());
        out.put("generatedAt", System.currentTimeMillis());
        return out;
    }

    /** 取配置并断言可用；不可用时抛出带具体原因与配置指引的 IllegalArgumentException。 */
    private AiConfig requireReady() {
        AiConfig cfg = store.get();
        if (!cfg.enabled) {
            throw new IllegalArgumentException(
                    "AI 助手未启用：请先在「系统设置 → AI 助手」打开「启用」开关并保存配置，再测试连接");
        }
        if (cfg.baseUrl == null || cfg.baseUrl.isBlank()) {
            throw new IllegalArgumentException(
                    "AI 端点地址未填写：请先在「系统设置 → AI 助手」填写端点地址并保存配置");
        }
        if (cfg.model == null || cfg.model.isBlank()) {
            throw new IllegalArgumentException(
                    "AI 模型名未填写：请先在「系统设置 → AI 助手」填写模型名并保存配置");
        }
        return cfg;
    }

    /** 配置是否可用。 */
    private static boolean isReady(AiConfig cfg) {
        return cfg.enabled && cfg.baseUrl != null && !cfg.baseUrl.isBlank()
                && cfg.model != null && !cfg.model.isBlank();
    }

    /** 拼装系统提示词：角色约束 + 实时监控摘要。 */
    private String systemPrompt(AuthPrincipal principal) {
        String ctx = context == null ? "" : context.build(principal);
        return "你是北辰运维平台的 AI 运维助手。你只能依据下面提供的实时监控摘要回答，"
                + "用中文简洁回答，给出可执行的排查或处置建议。不要编造摘要中没有的数据；"
                + "如果信息不足，请明确说明还需要查看哪些页面或指标。\n\n"
                + "【实时监控摘要】\n" + ctx;
    }
}
