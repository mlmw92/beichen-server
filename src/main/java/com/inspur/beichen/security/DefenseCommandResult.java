package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Agent 对防护指令的执行结果回执。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseCommandResult {
    /** 对应指令 ID。 */
    public String commandId = "";
    /** 执行状态（running/succeeded/failed）。 */
    public String state = "";
    /** 结果说明。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    /** 更新时间。 */
    public long updatedAt;
}
