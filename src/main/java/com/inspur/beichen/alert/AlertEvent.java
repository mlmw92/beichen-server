package com.inspur.beichen.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * 告警事件（触发或恢复时产生），字段与 Go 版 {@code model.AlertEvent} 对应。
 * 事件写入时序库时 ID 不落库，读取后由接口层按 rule|node|instance 派生稳定 ID。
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

    public static final String STATE_FIRING = "firing";
    public static final String STATE_RESOLVED = "resolved";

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

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    public AlertEvent withId(String newId) {
        return toBuilder().id(newId).build();
    }

    public boolean isTest() {
        return Boolean.TRUE.equals(test);
    }

    public boolean isSuppressed() {
        return Boolean.TRUE.equals(suppressed);
    }

    public long eventTime() {
        return endsAt != 0 ? endsAt : startsAt;
    }

    public Builder toBuilder() {
        return new Builder().copyFrom(this);
    }

    public static Builder builder() {
        return new Builder();
    }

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

        public AlertEvent build() {
            return new AlertEvent(id, ruleId, ruleName, ruleType, node, nodeIp, instance, metric,
                    value, operator, threshold, severity, state, message, startsAt, endsAt,
                    suppressed, suppressedBy, groupKey, notifyChannels, test, labels);
        }
    }
}
