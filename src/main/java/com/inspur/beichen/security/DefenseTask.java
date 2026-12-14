package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 防护任务全生命周期记录，JSON 字段为扁平结构（与 Go 版 DefenseTask 兼容）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseTask {
    public String id = "";
    public String type = "";
    public String node = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> ignoreIPs = new ArrayList<>();
    public long createdAt;
    public long expiresAt;
    public String state = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String operator;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String operatorIP;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long deliveredAt;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long runningAt;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long doneAt;
}
