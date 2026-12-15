package com.inspur.beichen.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从日志正文提取结构化字段（JSON 或 key=value），并过滤敏感字段、限制数量与长度。 */
public final class LogFields {

    /** 单行最多提取的字段数。 */
    public static final int MAX_FIELDS_PER_LINE = 16;
    /** 字段值最大字节数。 */
    public static final int MAX_FIELD_VALUE_BYTES = 256;

    /** JSON 解析器。 */
    private static final ObjectMapper OM = new ObjectMapper();
    /** key=value 形态的正则（支持双引号、单引号与裸值）。 */
    private static final Pattern KV = Pattern.compile(
            "(?:^|[\\s,;\\[\\(])([A-Za-z_][A-Za-z0-9_.-]{0,63})=(?:\"([^\"]{0,256})\"|'([^']{0,256})'|([^\\s,;\\)\\]]{1,256}))");
    private static final Set<String> SENSITIVE = Set.of(
            "password", "passwd", "pwd", "secret", "token", "access_token", "refresh_token",
            "api_key", "apikey", "authorization", "cookie", "set-cookie", "private_key",
            "privatekey", "client_secret", "passphrase", "session", "sessionid", "session_id", "credential");

    /** 工具类，禁止实例化。 */
    private LogFields() {
    }

    /**
     * 提取结构化字段：正文以 '{' 开头时优先按 JSON 对象解析，否则按 key=value 解析；
     * 空文本或未提取到字段返回 null。
     */
    public static Map<String, String> extract(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.charAt(0) == '{') {
            Map<String, String> json = extractJson(trimmed);
            if (!json.isEmpty()) {
                return json;
            }
        }
        return extractKv(trimmed);
    }

    /** 解析 JSON 对象并扁平化为字段映射；非对象或解析失败返回空 Map。 */
    private static Map<String, String> extractJson(String text) {
        try {
            JsonNode root = OM.readTree(text);
            if (!root.isObject()) {
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            flatten(out, "", root, 0);
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** 递归扁平化 JSON 对象（最多 2 层嵌套），子字段名以 "." 拼接前缀。 */
    private static void flatten(Map<String, String> out, String prefix, JsonNode node, int depth) {
        if (out.size() >= MAX_FIELDS_PER_LINE || depth > 2) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext() && out.size() < MAX_FIELDS_PER_LINE) {
            Map.Entry<String, JsonNode> e = it.next();
            String name = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            JsonNode v = e.getValue();
            if (v.isTextual()) {
                add(out, name, v.asText());
            } else if (v.isNumber()) {
                add(out, name, v.asText());
            } else if (v.isBoolean()) {
                add(out, name, v.asBoolean() ? "true" : "false");
            } else if (v.isObject() && depth < 2) {
                flatten(out, name, v, depth + 1);
            }
        }
    }

    /** 按 key=value 正则提取字段；未匹配到返回 null。 */
    private static Map<String, String> extractKv(String text) {
        Matcher m = KV.matcher(text);
        Map<String, String> out = new LinkedHashMap<>();
        while (m.find() && out.size() < MAX_FIELDS_PER_LINE) {
            String value = m.group(2);
            if (value == null || value.isEmpty()) value = m.group(3);
            if (value == null || value.isEmpty()) value = m.group(4);
            add(out, m.group(1), value == null ? "" : value);
        }
        return out.isEmpty() ? null : out;
    }

    /** 写入字段：丢弃非法字段名与敏感字段（按最后一段字段名匹配），并截断过长值。 */
    private static void add(Map<String, String> out, String name, String value) {
        if (!LogValidation.validFieldName(name)) {
            return;
        }
        String last = name;
        int dot = last.lastIndexOf('.');
        if (dot >= 0) {
            last = last.substring(dot + 1);
        }
        if (SENSITIVE.contains(last.toLowerCase(Locale.ROOT))) {
            return;
        }
        String v = value == null ? "" : value;
        if (v.length() > MAX_FIELD_VALUE_BYTES) {
            v = v.substring(0, MAX_FIELD_VALUE_BYTES);
        }
        out.put(name, v);
    }
}
