package com.inspur.beichen.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 告警规则，字段与 Go 版 {@code model.AlertRule} 一一对应。
 *
 * <p>JSON 字段名保持 camelCase（前端契约），YAML 持久化由 {@link RuleStore}
 * 用全小写命名策略写出，保证 Go 版 yaml.v3 能读回。</p>
 *
 * @param id             规则 ID
 * @param name           规则名称
 * @param type           规则类型（空字符串等价于 threshold）
 * @param metric         指标名（阈值类规则使用）
 * @param operator       比较运算符
 * @param threshold      阈值
 * @param forDuration    持续时长，满足条件达到该时长才触发（JSON 字段名 for）
 * @param severity       告警级别
 * @param group          节点分组
 * @param scope          作用范围（all/group/nodes 等）
 * @param nodes          指定节点列表
 * @param notifyChannels 通知渠道列表（JSON 字段名 notify）
 * @param enabled        是否启用
 * @param silenced       是否静默
 * @param silenceUntil   静默截止时间戳（毫秒）
 * @param service        关联服务
 * @param topology       拓扑类型
 * @param category       规则分类
 * @param expr           PromQL 表达式（promql 类规则使用）
 * @param quietPeriods   静默时段列表
 * @param escalation     升级策略
 * @param templateGroup  通知模板组
 * @param desc           规则描述
 * @param createdAt      创建时间戳（毫秒）
 * @param updatedAt      更新时间戳（毫秒）
 */
public record AlertRule(
        String id,
        String name,
        @JsonInclude(JsonInclude.Include.NON_NULL) String type,
        String metric,
        String operator,
        double threshold,
        @JsonProperty("for") String forDuration,
        String severity,
        String group,
        String scope,
        List<String> nodes,
        @JsonProperty("notify") List<String> notifyChannels,
        boolean enabled,
        boolean silenced,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long silenceUntil,
        @JsonInclude(JsonInclude.Include.NON_NULL) String service,
        @JsonInclude(JsonInclude.Include.NON_NULL) String topology,
        @JsonInclude(JsonInclude.Include.NON_NULL) String category,
        @JsonInclude(JsonInclude.Include.NON_NULL) String expr,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<QuietPeriod> quietPeriods,
        @JsonInclude(JsonInclude.Include.NON_NULL) Escalation escalation,
        @JsonInclude(JsonInclude.Include.NON_NULL) String templateGroup,
        @JsonInclude(JsonInclude.Include.NON_NULL) String desc,
        long createdAt,
        long updatedAt) {

    /** 规则类型常量，与 Go 版一致（空字符串等价于 threshold）。 */
    public static final String TYPE_NODE_OFFLINE = "node_offline";
    /** 规则类型：服务/实例离线。 */
    public static final String TYPE_SERVICE_DOWN = "service_down";
    /** 规则类型：主从角色变化。 */
    public static final String TYPE_ROLE_CHANGE = "role_change";
    /** 规则类型：集群状态损坏。 */
    public static final String TYPE_CLUSTER_FAULT = "cluster_fault";
    /** 规则类型：安全事件。 */
    public static final String TYPE_SECURITY_EVENT = "security_event";
    /** 规则类型：PromQL 表达式。 */
    public static final String TYPE_PROMQL = "promql";

    /** 紧凑构造器：把核心字符串字段的 null 归一化为空字符串。 */
    public AlertRule {
        id = nz(id);
        name = nz(name);
        metric = nz(metric);
        operator = nz(operator);
        forDuration = nz(forDuration);
        severity = nz(severity);
        group = nz(group);
        scope = nz(scope);
    }

    /** null 转空字符串。 */
    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 返回替换了 ID 的规则副本。 */
    public AlertRule withId(String newId) {
        return toBuilder().id(newId).build();
    }

    /** 播种/导入时设置 ID 与创建、更新时间。 */
    public AlertRule withIdentity(String newId, long timestamp) {
        return toBuilder().id(newId).createdAt(timestamp).updatedAt(timestamp).build();
    }

    /** 返回替换了创建/更新时间的规则副本。 */
    public AlertRule withTimestamps(long created, long updated) {
        return toBuilder().createdAt(created).updatedAt(updated).build();
    }

    /** 返回启用状态被替换的规则副本。 */
    public AlertRule withEnabled(boolean value) {
        return toBuilder().enabled(value).build();
    }

    /** 返回静默状态与截止时间被替换的规则副本。 */
    public AlertRule withSilence(boolean silenced, Long until) {
        return toBuilder().silenced(silenced).silenceUntil(until).build();
    }

    /** 转为 Builder 并复制当前全部字段。 */
    public Builder toBuilder() {
        return new Builder().copyFrom(this);
    }

    /** 创建空 Builder。 */
    public static Builder builder() {
        return new Builder();
    }

    /** {@link AlertRule} 的构建器，用于增量修改规则字段。 */
    public static final class Builder {
        private String id = "";
        private String name = "";
        private String type;
        private String metric = "";
        private String operator = "";
        private double threshold;
        private String forDuration = "";
        private String severity = "";
        private String group = "";
        private String scope = "";
        private List<String> nodes;
        private List<String> notifyChannels;
        private boolean enabled;
        private boolean silenced;
        private Long silenceUntil;
        private String service;
        private String topology;
        private String category;
        private String expr;
        private List<QuietPeriod> quietPeriods;
        private Escalation escalation;
        private String templateGroup;
        private String desc;
        private long createdAt;
        private long updatedAt;

        /** 从已有规则复制全部字段到本构建器。 */
        private Builder copyFrom(AlertRule r) {
            id = r.id();
            name = r.name();
            type = r.type();
            metric = r.metric();
            operator = r.operator();
            threshold = r.threshold();
            forDuration = r.forDuration();
            severity = r.severity();
            group = r.group();
            scope = r.scope();
            nodes = r.nodes();
            notifyChannels = r.notifyChannels();
            enabled = r.enabled();
            silenced = r.silenced();
            silenceUntil = r.silenceUntil();
            service = r.service();
            topology = r.topology();
            category = r.category();
            expr = r.expr();
            quietPeriods = r.quietPeriods();
            escalation = r.escalation();
            templateGroup = r.templateGroup();
            desc = r.desc();
            createdAt = r.createdAt();
            updatedAt = r.updatedAt();
            return this;
        }

        public Builder id(String v) { id = v; return this; }
        public Builder name(String v) { name = v; return this; }
        public Builder type(String v) { type = v; return this; }
        public Builder metric(String v) { metric = v; return this; }
        public Builder operator(String v) { operator = v; return this; }
        public Builder threshold(double v) { threshold = v; return this; }
        public Builder forDuration(String v) { forDuration = v; return this; }
        public Builder severity(String v) { severity = v; return this; }
        public Builder group(String v) { group = v; return this; }
        public Builder scope(String v) { scope = v; return this; }
        public Builder nodes(List<String> v) { nodes = v; return this; }
        public Builder notify(List<String> v) { notifyChannels = v; return this; }
        public Builder enabled(boolean v) { enabled = v; return this; }
        public Builder silenced(boolean v) { silenced = v; return this; }
        public Builder silenceUntil(Long v) { silenceUntil = v; return this; }
        public Builder service(String v) { service = v; return this; }
        public Builder topology(String v) { topology = v; return this; }
        public Builder category(String v) { category = v; return this; }
        public Builder expr(String v) { expr = v; return this; }
        public Builder quietPeriods(List<QuietPeriod> v) { quietPeriods = v; return this; }
        public Builder escalation(Escalation v) { escalation = v; return this; }
        public Builder templateGroup(String v) { templateGroup = v; return this; }
        public Builder desc(String v) { desc = v; return this; }
        public Builder createdAt(long v) { createdAt = v; return this; }
        public Builder updatedAt(long v) { updatedAt = v; return this; }

        /** 构建不可变规则对象。 */
        public AlertRule build() {
            return new AlertRule(id, name, type, metric, operator, threshold, forDuration, severity,
                    group, scope, nodes, notifyChannels, enabled, silenced, silenceUntil, service, topology,
                    category, expr, quietPeriods, escalation, templateGroup, desc, createdAt, updatedAt);
        }
    }
}
