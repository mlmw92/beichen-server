package com.inspur.beichen.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LogFields {

    public static final int MAX_FIELDS_PER_LINE = 16;
    public static final int MAX_FIELD_VALUE_BYTES = 256;

    private static final ObjectMapper OM = new ObjectMapper();
    private static final Pattern KV = Pattern.compile(
            "(?:^|[\\s,;\\[\\(])([A-Za-z_][A-Za-z0-9_.-]{0,63})=(?:\"([^\"]{0,256})\"|'([^']{0,256})'|([^\\s,;\\)\\]]{1,256}))");
    private static final Set<String> SENSITIVE = Set.of(
            "password", "passwd", "pwd", "secret", "token", "access_token", "refresh_token",
            "api_key", "apikey", "authorization", "cookie", "set-cookie", "private_key",
            "privatekey", "client_secret", "passphrase", "session", "sessionid", "session_id", "credential");

    private LogFields() {
    }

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
