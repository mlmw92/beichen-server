package com.inspur.beichen.lang;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 与 Go time.ParseDuration 对齐的 duration 解析，额外接受 d（天）。 */
public final class GoDuration {

    /** 单个「数字 + 单位」片段（支持小数与 Go 的 µs/μs 写法，额外支持 d 天）。 */
    private static final Pattern PART = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(ns|us|µs|μs|ms|s|m|h|d)");

    /** 工具类，禁止实例化。 */
    private GoDuration() {
    }

    /**
     * 解析 duration 字符串（如 "1h30m"、"-5s"、"2d"）；格式非法时抛出 IllegalArgumentException。
     */
    public static Duration parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("duration 不能为空");
        }
        String s = value.trim();
        if (s.equals("0")) {
            return Duration.ZERO;
        }
        boolean negative = s.startsWith("-");
        if (negative) {
            s = s.substring(1);
        }
        Matcher m = PART.matcher(s);
        int pos = 0;
        long nanos = 0;
        while (m.find()) {
            if (m.start() != pos) {
                throw new IllegalArgumentException("duration 非法: " + value);
            }
            double n = Double.parseDouble(m.group(1));
            nanos += switch (m.group(2)) {
                case "ns" -> (long) n;
                case "us", "µs", "μs" -> (long) (n * 1_000);
                case "ms" -> (long) (n * 1_000_000);
                case "s" -> (long) (n * 1_000_000_000L);
                case "m" -> (long) (n * 60L * 1_000_000_000L);
                case "h" -> (long) (n * 3600L * 1_000_000_000L);
                case "d" -> (long) (n * 24L * 3600L * 1_000_000_000L);
                default -> throw new IllegalArgumentException("duration 单位非法: " + m.group(2));
            };
            pos = m.end();
        }
        if (pos != s.length() || pos == 0) {
            throw new IllegalArgumentException("duration 非法: " + value);
        }
        return Duration.ofNanos(negative ? -nanos : nanos);
    }

    /** 解析 duration 并转为毫秒。 */
    public static long millis(String value) {
        return parse(value).toMillis();
    }
}
