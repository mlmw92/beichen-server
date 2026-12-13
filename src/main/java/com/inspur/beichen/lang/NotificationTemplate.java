package com.inspur.beichen.lang;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通知模板的最小渲染器：支持 {{.Field}} 与 {{if .Field}}...{{end}}。
 * 与 Go text/template 的常用样例对齐；复杂模板由后续计划替换为专用引擎。
 */
public final class NotificationTemplate {

    private static final Pattern IF = Pattern.compile(
            "\\{\\{\\s*if\\s+\\.([A-Za-z_][A-Za-z0-9_.]*)\\s*}}(.*?)" +
                    "(?:\\{\\{\\s*else\\s*}}(.*?))?\\{\\{\\s*end\\s*}}",
            Pattern.DOTALL);
    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*\\.([A-Za-z_][A-Za-z0-9_.]*)\\s*}}");

    private NotificationTemplate() {
    }

    public static String render(String template, Map<String, Object> data) {
        if (template == null) {
            return "";
        }
        String out = renderIf(template, data);
        Matcher m = VAR.matcher(out);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = value(data, m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : String.valueOf(v)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String renderIf(String template, Map<String, Object> data) {
        Matcher m = IF.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = value(data, m.group(1));
            boolean truthy = v != null && !(v instanceof Boolean b && !b)
                    && !(v instanceof String s && s.isEmpty());
            String chosen = truthy ? m.group(2) : (m.group(3) == null ? "" : m.group(3));
            m.appendReplacement(sb, Matcher.quoteReplacement(chosen));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Object value(Map<String, Object> data, String path) {
        if (data == null) {
            return null;
        }
        Object cur = data;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> map)) {
                return null;
            }
            cur = map.get(part);
        }
        return cur;
    }
}
