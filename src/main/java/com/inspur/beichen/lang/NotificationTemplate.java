package com.inspur.beichen.lang;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通知模板的最小渲染器：支持 {{.Field}} 与 {{if .Field}}...{{end}}。
 * 与 Go text/template 的常用样例对齐；复杂模板由后续计划替换为专用引擎。
 */
public final class NotificationTemplate {

    /** 匹配 {{if .Field}}...{{else}}...{{end}} 块（else 可选，支持跨行）。 */
    private static final Pattern IF = Pattern.compile(
            "\\{\\{\\s*if\\s+\\.([A-Za-z_][A-Za-z0-9_.]*)\\s*}}(.*?)" +
                    "(?:\\{\\{\\s*else\\s*}}(.*?))?\\{\\{\\s*end\\s*}}",
            Pattern.DOTALL);
    /** 匹配 {{.Field}} 变量占位符。 */
    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*\\.([A-Za-z_][A-Za-z0-9_.]*)\\s*}}");

    /** 工具类，禁止实例化。 */
    private NotificationTemplate() {
    }

    /**
     * 渲染模板：先处理 if/else 条件块，再替换变量占位符；null 模板返回空串，缺失字段渲染为空串。
     */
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

    /** 处理条件块：字段值非 null、非 false、非空串视为真，选择对应分支内容。 */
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

    /** 按点分路径从嵌套 Map 中取值，路径不存在或中间节点非 Map 时返回 null。 */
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
