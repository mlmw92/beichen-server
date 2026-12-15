package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/** 单条安全事件，结构与 Go 版 {@code model.SecurityEvent} 的 JSON 形状一致。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityEvent {
    /** 事件 ID（用于去重）。 */
    public String id = "";
    /** 节点名。 */
    public String node = "";
    /** 节点 IP。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String nodeIp;
    /** 事件分类。 */
    public String category = "";
    /** 严重级别（critical/warning/info）。 */
    public String severity = "";
    /** 事件描述。 */
    public String message = "";
    /** 扩展详情。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> detail;
    /** 来源 IP。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String sourceIp;
    /** 来源地理位置。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String sourceLocation;
    /** 关联用户。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String user;
    /** 事件时间（毫秒时间戳）。 */
    public long timestamp;
    /** 封禁信息。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public BanInfo banInfo;

    /** 事件关联的封禁信息。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BanInfo {
        /** 动作。 */
        public String action = "";
        /** 被封禁 IP。 */
        public String ip = "";
        /** 所属 jail。 */
        public String jail = "";
        /** 失败次数。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String failures;
        /** 封禁原因。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String reason;
    }

    /** 浅拷贝事件（detail map 也复制一份），避免查询接口补全字段时污染存储。 */
    public SecurityEvent copy() {
        SecurityEvent c = new SecurityEvent();
        c.id = id;
        c.node = node;
        c.nodeIp = nodeIp;
        c.category = category;
        c.severity = severity;
        c.message = message;
        c.detail = detail == null ? null : new LinkedHashMap<>(detail);
        c.sourceIp = sourceIp;
        c.sourceLocation = sourceLocation;
        c.user = user;
        c.timestamp = timestamp;
        if (banInfo != null) {
            BanInfo b = new BanInfo();
            b.action = banInfo.action;
            b.ip = banInfo.ip;
            b.jail = banInfo.jail;
            b.failures = banInfo.failures;
            b.reason = banInfo.reason;
            c.banInfo = b;
        }
        return c;
    }
}
