package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 防护任务全生命周期记录，JSON 字段为扁平结构（与 Go 版 DefenseTask 兼容）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseTask {
    /** 任务/指令 ID。 */
    public String id = "";
    /** 动作类型。 */
    public String type = "";
    /** 目标节点。 */
    public String node = "";
    /** 白名单 IP。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> ignoreIPs = new ArrayList<>();
    /** 创建时间。 */
    public long createdAt;
    /** 过期时间。 */
    public long expiresAt;
    /** 状态（queued/delivered/running/succeeded/failed/expired）。 */
    public String state = "";
    /** 状态说明或错误信息。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    /** 操作者用户名。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String operator;
    /** 操作者 IP。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String operatorIP;
    /** 下发时间。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long deliveredAt;
    /** 开始执行时间。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long runningAt;
    /** 完成时间。 */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long doneAt;
}
