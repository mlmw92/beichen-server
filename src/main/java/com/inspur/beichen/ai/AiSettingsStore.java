package com.inspur.beichen.ai;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 助手配置存储：持久化到配置文档 {@code ai}（含 API Key，使用主密钥 AES-GCM 加密），
 * 与 Go 版共用命名空间；读取时兼容 camelCase 与 snake_case 字段。
 */
public class AiSettingsStore {

    /** 配置文档命名空间（与 Go 版一致）。 */
    public static final String NAMESPACE = "ai";
    /** 默认单次调用超时（秒）。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 60;
    /** 默认最大输出 tokens。 */
    public static final int DEFAULT_MAX_TOKENS = 1024;
    /** 默认采样温度。 */
    public static final double DEFAULT_TEMPERATURE = 0.2;

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(AiSettingsStore.class);

    /** 配置文档持久化器。 */
    private final ConfigDocumentPersister persister;
    /** YAML 编解码器。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .build();
    /** 当前内存配置。 */
    private AiConfig cfg = new AiConfig();

    /** 使用配置文档存储与主密钥构造并加载已有配置。 */
    public AiSettingsStore(ConfigDocumentStore documents, byte[] masterKey) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, masterKey, "yaml");
        load();
    }

    /** 从配置文档加载；文档缺失或损坏时回退默认配置，避免启动失败。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取 AI 配置失败，使用默认配置", e);
            return;
        }
        if (data == null || data.length == 0) {
            return;
        }
        try {
            JsonNode root = yaml.readTree(data);
            if (root == null || !root.isObject()) {
                return;
            }
            cfg = normalize(parse(root));
        } catch (Exception e) {
            LOG.warn("解析 AI 配置失败，使用默认配置", e);
        }
    }

    /** 从 JSON/YAML 树读取配置，兼容 camelCase 与 snake_case 字段名。 */
    private static AiConfig parse(JsonNode root) {
        AiConfig c = new AiConfig();
        c.enabled = bool(root, "enabled", false);
        c.baseUrl = text(root, "", "baseUrl", "base_url");
        c.model = text(root, "", "model");
        c.apiKey = text(root, "", "apiKey", "api_key");
        c.timeoutSeconds = integer(root, DEFAULT_TIMEOUT_SECONDS, "timeoutSeconds", "timeout_seconds");
        c.maxTokens = integer(root, DEFAULT_MAX_TOKENS, "maxTokens", "max_tokens");
        c.temperature = decimal(root, DEFAULT_TEMPERATURE, "temperature");
        c.allowSensitive = bool(root, "allowSensitive", false, "allow_sensitive");
        c.includeLogs = bool(root, "includeLogs", false, "include_logs");
        c.toolMode = text(root, "auto", "toolMode", "tool_mode");
        c.autoInvestigate = bool(root, "autoInvestigate", false, "auto_investigate");
        return c;
    }

    /** 归一化加载后的配置：清理首尾空白与尾斜杠，把越界参数收敛到合法范围。 */
    private static AiConfig normalize(AiConfig c) {
        c.baseUrl = c.baseUrl == null ? "" : c.baseUrl.trim();
        while (c.baseUrl.endsWith("/")) {
            c.baseUrl = c.baseUrl.substring(0, c.baseUrl.length() - 1);
        }
        c.model = c.model == null ? "" : c.model.trim();
        c.apiKey = c.apiKey == null ? "" : c.apiKey.trim();
        c.timeoutSeconds = Math.max(5, Math.min(600, c.timeoutSeconds));
        c.maxTokens = Math.max(64, Math.min(32768, c.maxTokens));
        c.temperature = Math.max(0, Math.min(2, c.temperature));
        if (!"auto".equals(c.toolMode) && !"native".equals(c.toolMode) && !"json".equals(c.toolMode)) {
            c.toolMode = "auto";
        }
        return c;
    }

    /** 读取第一个存在的文本字段。 */
    private static String text(JsonNode root, String def, String... names) {
        for (String name : names) {
            JsonNode n = root.get(name);
            if (n != null && !n.isNull()) {
                return n.asText();
            }
        }
        return def;
    }

    /** 读取第一个存在的布尔字段。 */
    private static boolean bool(JsonNode root, String name, boolean def, String... aliases) {
        JsonNode n = root.get(name);
        if (n == null) {
            for (String alias : aliases) {
                n = root.get(alias);
                if (n != null) break;
            }
        }
        return n == null || n.isNull() ? def : n.asBoolean(def);
    }

    /** 读取第一个存在的整数字段。 */
    private static int integer(JsonNode root, int def, String... names) {
        for (String name : names) {
            JsonNode n = root.get(name);
            if (n != null && n.isNumber()) {
                return n.asInt(def);
            }
            if (n != null && n.isTextual()) {
                try {
                    return Integer.parseInt(n.asText().trim());
                } catch (NumberFormatException ignored) {
                    // 忽略非法文本，继续找下一个别名
                }
            }
        }
        return def;
    }

    /** 读取第一个存在的浮点字段。 */
    private static double decimal(JsonNode root, double def, String... names) {
        for (String name : names) {
            JsonNode n = root.get(name);
            if (n != null && n.isNumber()) {
                return n.asDouble(def);
            }
            if (n != null && n.isTextual()) {
                try {
                    return Double.parseDouble(n.asText().trim());
                } catch (NumberFormatException ignored) {
                    // 忽略非法文本
                }
            }
        }
        return def;
    }

    /** 返回当前配置副本。 */
    public synchronized AiConfig get() {
        return cfg.copy();
    }

    /** 是否已配置 API Key。 */
    public synchronized boolean hasApiKey() {
        return cfg.apiKey != null && !cfg.apiKey.isBlank();
    }

    /** 是否可用：已启用且端点与模型都已填写（本地模型可不填 Key）。 */
    public synchronized boolean ready() {
        return cfg.enabled && cfg.baseUrl != null && !cfg.baseUrl.isBlank()
                && cfg.model != null && !cfg.model.isBlank();
    }

    /**
     * 校验并保存配置：端点必须为 http(s)，启用时端点与模型必填，
     * API Key 留空表示沿用已保存值。
     */
    public synchronized AiConfig save(AiConfig input) {
        AiConfig c = input == null ? new AiConfig() : input.copy();
        c.baseUrl = c.baseUrl == null ? "" : c.baseUrl.trim();
        while (c.baseUrl.endsWith("/")) {
            c.baseUrl = c.baseUrl.substring(0, c.baseUrl.length() - 1);
        }
        if (!c.baseUrl.isEmpty() && !c.baseUrl.matches("(?i)^https?://.+")) {
            throw new IllegalArgumentException("端点地址必须是 http(s):// 开头");
        }
        c.model = c.model == null ? "" : c.model.trim();
        if (c.enabled && c.baseUrl.isEmpty()) {
            throw new IllegalArgumentException("启用时必须填写端点地址");
        }
        if (c.enabled && c.model.isEmpty()) {
            throw new IllegalArgumentException("启用时必须填写模型名");
        }
        if (c.timeoutSeconds < 5 || c.timeoutSeconds > 600) {
            throw new IllegalArgumentException("单次调用超时需在 5..600 秒之间");
        }
        if (c.maxTokens < 64 || c.maxTokens > 32768) {
            throw new IllegalArgumentException("最大输出 tokens 需在 64..32768 之间");
        }
        if (c.temperature < 0 || c.temperature > 2) {
            throw new IllegalArgumentException("温度需在 0..2 之间");
        }
        if (!"auto".equals(c.toolMode) && !"native".equals(c.toolMode) && !"json".equals(c.toolMode)) {
            c.toolMode = "auto";
        }
        c.apiKey = c.apiKey == null ? "" : c.apiKey.trim();
        if (c.apiKey.isEmpty()) {
            c.apiKey = cfg.apiKey == null ? "" : cfg.apiKey;
        }
        byte[] data;
        try {
            data = yaml.writeValueAsBytes(c);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 AI 配置失败", e);
        }
        persister.save(data, "system");
        cfg = c;
        return cfg.copy();
    }

    /** 构造接口返回视图：apiKey 恒为空，另给 hasApiKey 与 ready 标记。 */
    public synchronized Map<String, Object> publicView() {
        Map<String, Object> masked = new LinkedHashMap<>();
        masked.put("enabled", cfg.enabled);
        masked.put("baseUrl", cfg.baseUrl == null ? "" : cfg.baseUrl);
        masked.put("model", cfg.model == null ? "" : cfg.model);
        masked.put("apiKey", "");
        masked.put("timeoutSeconds", cfg.timeoutSeconds);
        masked.put("maxTokens", cfg.maxTokens);
        masked.put("temperature", cfg.temperature);
        masked.put("allowSensitive", cfg.allowSensitive);
        masked.put("includeLogs", cfg.includeLogs);
        masked.put("toolMode", cfg.toolMode);
        masked.put("autoInvestigate", cfg.autoInvestigate);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("config", masked);
        out.put("hasApiKey", hasApiKey());
        out.put("ready", ready());
        return out;
    }
}
