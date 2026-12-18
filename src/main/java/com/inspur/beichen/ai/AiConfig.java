package com.inspur.beichen.ai;

/**
 * AI 助手配置：OpenAI 兼容端点、模型、API Key 与生成参数。
 * 字段名与 Go 版 /api/v1/ai/config 契约保持一致，便于前端直接绑定。
 */
public class AiConfig {
    /** 是否启用 AI 助手；默认关闭，避免离线部署产生额外外呼。 */
    public boolean enabled = false;
    /** OpenAI 兼容端点地址（如 https://api.deepseek.com/v1）。 */
    public String baseUrl = "";
    /** 模型标识（如 deepseek-chat）。 */
    public String model = "";
    /** API Key；接口返回时恒为空，保存时留空表示沿用已保存值。 */
    public String apiKey = "";
    /** 单次模型调用超时（秒），默认 60。 */
    public int timeoutSeconds = 60;
    /** 单次回复最大输出 tokens，默认 1024。 */
    public int maxTokens = 1024;
    /** 采样温度，默认 0.2。 */
    public double temperature = 0.2;
    /** 是否允许发送敏感内容（预留，与前端配置项保持一致）。 */
    public boolean allowSensitive = false;
    /** 是否发送日志正文（预留）。 */
    public boolean includeLogs = false;
    /** 工具调用协议（预留：auto/native/json）。 */
    public String toolMode = "auto";
    /** 告警自动调查开关（预留）。 */
    public boolean autoInvestigate = false;

    /** 返回字段副本，避免调用方修改存储中的对象。 */
    public AiConfig copy() {
        AiConfig c = new AiConfig();
        c.enabled = enabled;
        c.baseUrl = baseUrl;
        c.model = model;
        c.apiKey = apiKey;
        c.timeoutSeconds = timeoutSeconds;
        c.maxTokens = maxTokens;
        c.temperature = temperature;
        c.allowSensitive = allowSensitive;
        c.includeLogs = includeLogs;
        c.toolMode = toolMode;
        c.autoInvestigate = autoInvestigate;
        return c;
    }
}
