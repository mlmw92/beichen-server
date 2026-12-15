package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 服务端下发给 Agent 的结构化防护指令。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseCommand {
    /** 指令 ID。 */
    public String id = "";
    /** 动作类型（enable/disable/status）。 */
    public String type = "";
    /** 目标节点。 */
    public String node = "";
    /** 防护白名单 IP（不会被封禁）。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> ignoreIPs = new ArrayList<>();
    /** 创建时间。 */
    public long createdAt;
    /** 过期时间。 */
    public long expiresAt;

    /** 深拷贝指令。 */
    public DefenseCommand copy() {
        DefenseCommand c = new DefenseCommand();
        c.id = id;
        c.type = type;
        c.node = node;
        c.ignoreIPs = ignoreIPs == null ? new ArrayList<>() : new ArrayList<>(ignoreIPs);
        c.createdAt = createdAt;
        c.expiresAt = expiresAt;
        return c;
    }
}
