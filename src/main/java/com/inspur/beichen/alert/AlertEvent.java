package com.inspur.beichen.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * 告警事件（触发或恢复时产生），字段与 Go 版 {@code model.AlertEvent} 对应。
 * 事件写入时序库时 ID 不落库，读取后由接口层按 rule|node|instance 派生稳定 ID。
 *
 * @param id             事件 ID（不落时序库，读取后由接口层派生）
 * @param ruleId         规则 ID
 * @param ruleName       规则名称
 * @param ruleType       规则类型（threshold/node_offline/promql 等）
 * @param node           被监控节点（主机名）
 * @param nodeIp         节点 IP
 * @param instance       监控实例（中间件地址等）
 * @param metric         指标名
 * @param value          触发时的指标值
 * @param operator       比较运算符（>、<、== 等）
 * @param threshold      规则阈值
 * @param severity       告警级别（critical/warning/info）
 * @param state          事件状态（firing/resolved）
 * @param message        告警消息正文
 * @param startsAt       事件开始时间戳（毫秒）
 * @param endsAt         事件恢复时间戳（毫秒，firing 时为 0）
 * @param suppressed     是否被静默/抑制
 * @param suppressedBy   抑制来源说明
 * @param groupKey       告警分组键
 * @param notifyChannels 实际通知的渠道列表（JSON 字段名 notify）
 * @param test           是否为测试告警
 * @param labels         附加标签
 */
public record AlertEvent(
        String id,
        String ruleId,
        String ruleName,
        @JsonInclude(JsonInclude.Include.NON_NULL) String ruleType,
        String node,
        @JsonInclude(JsonInclude.Include.NON_NULL) String nodeIp,
        @JsonInclude(JsonInclude.Include.NON_NULL) String instance,
        String metric,
        double value,
        String operator,
        double threshold,
        String severity,
        String state,
        String message,
        long startsAt,
        long endsAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean suppressed,
        @JsonInclude(JsonInclude.Include.NON_NULL) String suppressedBy,
        @JsonInclude(JsonInclude.Include.NON_NULL) String groupKey,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("notify") List<String> notifyChannels,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean test,
        @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, String> labels) {

    /** 事件状态：触发中。 */
    public static final String STATE_FIRING = "firing";
    /** 事件状态：已恢复。 */
    public static final String STATE_RESOLVED = "resolved";

    /** 紧凑构造器：把可为 null 的字符串字段归一化为空字符串，避免下游 NPE。 */
    public AlertEvent {
        id = nz(id);
        ruleId = nz(ruleId);
        ruleName = nz(ruleName);
        node = nz(node);
        instance = nz(instance);
        metric = nz(metric);
        operator = nz(operator);
        severity = nz(severity);
        state = nz(state);
        message = nz(message);
    }

    /** null 转空字符串。 */
    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 返回替换了 ID 的事件副本。 */
    public AlertEvent withId(String newId) {
        return toBuilder().id(newId).build();
    }

    /** 是否为测试告警（test 为 TRUE）。 */
    public boolean isTest() {
        return Boolean.TRUE.equals(test);
    }

    /** 是否被抑制（suppressed 为 TRUE）。 */
    public boolean isSuppressed() {
        return Boolean.TRUE.equals(suppressed);
    }

    /** 事件时间：有恢复时间取 endsAt，否则取 startsAt。 */
    public long eventTime() {
        return endsAt != 0 ? endsAt : startsAt;
    }

    /** 转为 Builder 并复制当前全部字段。 */
    public Builder toBuilder() {
        return new Builder().copyFrom(this);
    }

    /** 创建空 Builder。 */
    public static Builder builder() {
        return new Builder();
    }

    /** {@link AlertEvent} 的构建器，用于增量修改事件字段。 */
    public static final class Builder {
        private String id = "";
        private String ruleId = "";
        private String ruleName = "";
        private String ruleType;
        private String node = "";
        private String nodeIp;
        private String instance = "";
        private String metric = "";
        private double value;
        private String operator = "";
        private double threshold;
        private String severity = "";
        private String state = STATE_FIRING;
        private String message = "";
        private long startsAt;
        private long endsAt;
        private Boolean suppressed;
        private String suppressedBy;
        private String groupKey;
        private List<String> notifyChannels;
        private Boolean test;
        private Map<String, String> labels;

        /** 从已有事件复制全部字段到本构建器。 */
        private Builder copyFrom(AlertEvent e) {
            id = e.id();
            ruleId = e.ruleId();
            ruleName = e.ruleName();
            ruleType = e.ruleType();
            node = e.node();
            nodeIp = e.nodeIp();
            instance = e.instance();
            metric = e.metric();
            value = e.value();
            operator = e.operator();
            threshold = e.threshold();
            severity = e.severity();
            state = e.state();
            message = e.message();
            startsAt = e.startsAt();
            endsAt = e.endsAt();
            suppressed = e.suppressed();
            suppressedBy = e.suppressedBy();
            groupKey = e.groupKey();
            notifyChannels = e.notifyChannels();
            test = e.test();
            labels = e.labels();
            return this;
        }

        public Builder id(String v) { id = v; return this; }
        public Builder ruleId(String v) { ruleId = v; return this; }
        public Builder ruleName(String v) { ruleName = v; return this; }
        public Builder ruleType(String v) { ruleType = v; return this; }
        public Builder node(String v) { node = v; return this; }
        public Builder nodeIp(String v) { nodeIp = v; return this; }
        public Builder instance(String v) { instance = v; return this; }
        public Builder metric(String v) { metric = v; return this; }
        public Builder value(double v) { value = v; return this; }
        public Builder operator(String v) { operator = v; return this; }
        public Builder threshold(double v) { threshold = v; return this; }
        public Builder severity(String v) { severity = v; return this; }
        public Builder state(String v) { state = v; return this; }
        public Builder message(String v) { message = v; return this; }
        public Builder startsAt(long v) { startsAt = v; return this; }
        public Builder endsAt(long v) { endsAt = v; return this; }
        public Builder suppressed(Boolean v) { suppressed = v; return this; }
        public Builder suppressedBy(String v) { suppressedBy = v; return this; }
        public Builder groupKey(String v) { groupKey = v; return this; }
        public Builder notify(List<String> v) { notifyChannels = v; return this; }
        public Builder test(Boolean v) { test = v; return this; }
        public Builder labels(Map<String, String> v) { labels = v; return this; }

        /** 构建不可变事件对象。 */
        public AlertEvent build() {
            return new AlertEvent(id, ruleId, ruleName, ruleType, node, nodeIp, instance, metric,
                    value, operator, threshold, severity, state, message, startsAt, endsAt,
                    suppressed, suppressedBy, groupKey, notifyChannels, test, labels);
        }
    }
}
