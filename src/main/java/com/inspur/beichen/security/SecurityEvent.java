package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/** 单条安全事件，结构与 Go 版 {@code model.SecurityEvent} 的 JSON 形状一致。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityEvent {
    public String id = "";
    public String node = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String nodeIp;
    public String category = "";
    public String severity = "";
    public String message = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> detail;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String sourceIp;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String sourceLocation;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String user;
    public long timestamp;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public BanInfo banInfo;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BanInfo {
        public String action = "";
        public String ip = "";
        public String jail = "";
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String failures;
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
