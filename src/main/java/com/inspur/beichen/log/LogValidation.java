package com.inspur.beichen.log;

import java.util.Locale;
import java.util.regex.Pattern;

public final class LogValidation {

    public static final int MAX_LINE_BYTES = 8 << 10;
    public static final int MAX_LINES_PER_BATCH = 20_000;
    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 1000;
    public static final int MAX_KEYWORD_LEN = 256;
    public static final int MAX_REGEX_LEN = 256;
    public static final int MAX_FIELD_FILTERS = 8;
    public static final int MAX_POD_FILTERS = 8;

    private static final Pattern SOURCE = Pattern.compile("^[a-z][a-z0-9_]{1,31}$");
    private static final Pattern PATTERN_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,31}$");
    private static final Pattern ORIGIN_PART = Pattern.compile("^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$");
    private static final Pattern FIELD_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern NODE_UNSAFE = Pattern.compile("[^A-Za-z0-9._-]");

    private LogValidation() {
    }

    public static boolean validSource(String s) {
        return s != null && SOURCE.matcher(s).matches();
    }

    public static boolean validPatternName(String s) {
        return s != null && PATTERN_NAME.matcher(s).matches();
    }

    public static boolean validFieldName(String s) {
        return s != null && FIELD_NAME.matcher(s).matches();
    }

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

    public static long clampTs(long ts) {
        long now = System.currentTimeMillis();
        if (ts <= 0 || ts > now + 3_600_000L) {
            return now;
        }
        return ts;
    }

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

    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
