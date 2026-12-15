package com.inspur.beichen.log;

import java.util.Locale;
import java.util.regex.Pattern;

/** 日志上传与检索的输入校验与规范化工具。 */
public final class LogValidation {

    /** 单行最大字节数。 */
    public static final int MAX_LINE_BYTES = 8 << 10;
    /** 单批最大行数。 */
    public static final int MAX_LINES_PER_BATCH = 20_000;
    /** 检索默认条数。 */
    public static final int DEFAULT_LIMIT = 200;
    /** 检索最大条数。 */
    public static final int MAX_LIMIT = 1000;
    /** 关键词最大长度。 */
    public static final int MAX_KEYWORD_LEN = 256;
    /** 正则最大长度。 */
    public static final int MAX_REGEX_LEN = 256;
    /** 字段过滤条件上限。 */
    public static final int MAX_FIELD_FILTERS = 8;
    /** 容器过滤条件上限。 */
    public static final int MAX_POD_FILTERS = 8;

    /** 来源名规则。 */
    private static final Pattern SOURCE = Pattern.compile("^[a-z][a-z0-9_]{1,31}$");
    /** 模式名规则（会拼入指标名）。 */
    private static final Pattern PATTERN_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,31}$");
    /** 容器身份各段规则（小写 DNS 标签风格）。 */
    private static final Pattern ORIGIN_PART = Pattern.compile("^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$");
    /** 结构化字段名规则。 */
    private static final Pattern FIELD_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,63}$");
    /** 节点名中不安全字符。 */
    private static final Pattern NODE_UNSAFE = Pattern.compile("[^A-Za-z0-9._-]");

    /** 工具类，禁止实例化。 */
    private LogValidation() {
    }

    /** 来源名是否合法。 */
    public static boolean validSource(String s) {
        return s != null && SOURCE.matcher(s).matches();
    }

    /** 模式名是否合法。 */
    public static boolean validPatternName(String s) {
        return s != null && PATTERN_NAME.matcher(s).matches();
    }

    /** 结构化字段名是否合法。 */
    public static boolean validFieldName(String s) {
        return s != null && FIELD_NAME.matcher(s).matches();
    }

    /** 规范化节点名：裁剪空白、截断到 128 字符、不安全字符替换为下划线；无效时返回空串。 */
    public static String normalizeNode(String node) {
        if (node == null) {
            return "";
        }
        String s = node.trim();
        if (s.length() > 128) {
            s = s.substring(0, 128);
        }
        String out = NODE_UNSAFE.matcher(s).replaceAll("_");
        if (out.equals(".") || out.equals("..") || out.replace("_", "").isEmpty()) {
            return "";
        }
        return out;
    }

    /** 返回规范化后的身份；无身份返回 null。 */
    public static LogOrigin normalizeOrigin(LogOrigin o) {
        if (o == null) {
            return null;
        }
        LogOrigin out = new LogOrigin();
        out.namespace = lower(o.namespace);
        out.pod = lower(o.pod);
        out.container = lower(o.container);
        if (out.namespace.isEmpty() && out.pod.isEmpty() && out.container.isEmpty()) {
            return null;
        }
        for (String part : new String[]{out.namespace, out.pod, out.container}) {
            if (part.isEmpty() || part.length() > 253 || !ORIGIN_PART.matcher(part).matches()) {
                return null;
            }
        }
        return out;
    }

    /** 非空身份是否非法；空身份（旧 Agent 或普通文件日志）返回 false。 */
    public static boolean invalidOrigin(LogOrigin o) {
        if (o == null) {
            return false;
        }
        String ns = lower(o.namespace);
        String pod = lower(o.pod);
        String container = lower(o.container);
        if (ns.isEmpty() && pod.isEmpty() && container.isEmpty()) {
            return false;
        }
        return normalizeOrigin(o) == null;
    }

    /** 校正时间戳：非正数或超前当前时间 1 小时以上时回退为当前时间。 */
    public static long clampTs(long ts) {
        long now = System.currentTimeMillis();
        if (ts <= 0 || ts > now + 3_600_000L) {
            return now;
        }
        return ts;
    }

    /** 按 UTF-8 字节截断文本，并避免截断在多字节字符中间。 */
    public static String truncate(String text, int maxBytes) {
        if (text == null) {
            return "";
        }
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 去空白并转小写，null 转空串。 */
    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
