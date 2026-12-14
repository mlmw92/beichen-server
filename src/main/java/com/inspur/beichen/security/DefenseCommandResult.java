package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Agent 对防护指令的执行结果回执。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseCommandResult {
    public String commandId = "";
    public String state = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    public long updatedAt;
}
