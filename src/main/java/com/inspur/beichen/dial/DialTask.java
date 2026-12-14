package com.inspur.beichen.dial;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 拨测任务定义，字段与 Go 版 {@code dialtest.Task} 一一对应（JSON/YAML 均为 snake_case）。
 */
public record DialTask(
        @JsonProperty("id") String id,
        @JsonProperty("name") String name,
        @JsonProperty("type") String type,
        @JsonProperty("target") String target,
        @JsonProperty("interval") int interval,
        @JsonProperty("timeout") int timeout,
        @JsonProperty("fail_threshold") int failThreshold,
        @JsonProperty("enabled") boolean enabled,
        @JsonProperty("public") boolean isPublic,
        @JsonProperty("severity") String severity,
        @JsonProperty("notify") List<String> notifyChannels,
        @JsonProperty("cert_warn") int certWarn,
        @JsonProperty("cert_crit") int certCrit) {

    public static final String TYPE_HTTP = "http";
    public static final String TYPE_HTTPS = "https";
    public static final String TYPE_TCP = "tcp";
    public static final String TYPE_ICMP = "icmp";
    public static final int DEFAULT_INTERVAL_SECONDS = 60;
    public static final int DEFAULT_TIMEOUT_SECONDS = 10;
    public static final int DEFAULT_FAIL_THRESHOLD = 3;
    public static final int DEFAULT_CERT_WARN_DAYS = 30;
    public static final int DEFAULT_CERT_CRIT_DAYS = 7;

    public DialTask {
        id = id == null ? "" : id;
        name = name == null ? "" : name;
        type = type == null ? "" : type;
        target = target == null ? "" : target;
        severity = severity == null ? "" : severity;
        notifyChannels = notifyChannels == null ? List.of() : List.copyOf(notifyChannels);
    }

    /** 与 Go 版 normalizeTask 一致：非法间隔/超时回落默认值。 */
    public DialTask normalized() {
        int iv = interval <= 0 ? DEFAULT_INTERVAL_SECONDS : interval;
        int to = timeout <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeout;
        if (iv == interval && to == timeout) {
            return this;
        }
        return new DialTask(id, name, type, target, iv, to, failThreshold, enabled, isPublic,
                severity, notifyChannels, certWarn, certCrit);
    }

    public DialTask withId(String newId) {
        return new DialTask(newId, name, type, target, interval, timeout, failThreshold, enabled,
                isPublic, severity, notifyChannels, certWarn, certCrit);
    }

    /** 连续失败防抖阈值，≤ 0 使用默认 3 次。 */
    public int effectiveFailThreshold() {
        return failThreshold <= 0 ? DEFAULT_FAIL_THRESHOLD : failThreshold;
    }

    public int effectiveCertWarnDays() {
        return certWarn <= 0 ? DEFAULT_CERT_WARN_DAYS : certWarn;
    }

    public int effectiveCertCritDays() {
        return certCrit <= 0 ? DEFAULT_CERT_CRIT_DAYS : certCrit;
    }
}
