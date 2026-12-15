package com.inspur.beichen.dial;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 拨测任务定义，字段与 Go 版 {@code dialtest.Task} 一一对应（JSON/YAML 均为 snake_case）。
 *
 * @param id            任务 ID
 * @param name          任务名称
 * @param type          探测类型（http/https/tcp/icmp）
 * @param target        探测目标
 * @param interval      探测间隔（秒）
 * @param timeout       单次超时（秒）
 * @param failThreshold 连续失败阈值（防抖）
 * @param enabled       是否启用
 * @param isPublic      是否公开（无需数据范围限制）
 * @param severity      告警级别
 * @param notifyChannels 通知渠道列表
 * @param certWarn      证书过期预警天数
 * @param certCrit      证书过期严重告警天数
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

    /** 探测类型：HTTP。 */
    public static final String TYPE_HTTP = "http";
    /** 探测类型：HTTPS。 */
    public static final String TYPE_HTTPS = "https";
    /** 探测类型：TCP。 */
    public static final String TYPE_TCP = "tcp";
    /** 探测类型：ICMP。 */
    public static final String TYPE_ICMP = "icmp";
    /** 默认探测间隔（秒）。 */
    public static final int DEFAULT_INTERVAL_SECONDS = 60;
    /** 默认超时（秒）。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 10;
    /** 默认连续失败阈值。 */
    public static final int DEFAULT_FAIL_THRESHOLD = 3;
    /** 默认证书预警天数。 */
    public static final int DEFAULT_CERT_WARN_DAYS = 30;
    /** 默认证书严重告警天数。 */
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

    /** 返回替换 ID 后的新任务。 */
    public DialTask withId(String newId) {
        return new DialTask(newId, name, type, target, interval, timeout, failThreshold, enabled,
                isPublic, severity, notifyChannels, certWarn, certCrit);
    }

    /** 连续失败防抖阈值，≤ 0 使用默认 3 次。 */
    public int effectiveFailThreshold() {
        return failThreshold <= 0 ? DEFAULT_FAIL_THRESHOLD : failThreshold;
    }

    /** 证书预警天数，≤ 0 使用默认值。 */
    public int effectiveCertWarnDays() {
        return certWarn <= 0 ? DEFAULT_CERT_WARN_DAYS : certWarn;
    }

    /** 证书严重告警天数，≤ 0 使用默认值。 */
    public int effectiveCertCritDays() {
        return certCrit <= 0 ? DEFAULT_CERT_CRIT_DAYS : certCrit;
    }
}
