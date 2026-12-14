package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 服务端下发给 Agent 的结构化防护指令。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseCommand {
    public String id = "";
    public String type = "";
    public String node = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> ignoreIPs = new ArrayList<>();
    public long createdAt;
    public long expiresAt;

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
