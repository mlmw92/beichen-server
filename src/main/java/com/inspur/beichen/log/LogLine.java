package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** 单行日志：时间戳、命中模式名与正文。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class LogLine {
    /** 日志时间（毫秒时间戳）。 */
    public long ts;
    /** 命中的 Agent 日志模式名。 */
    public String pattern;
    /** 日志正文。 */
    public String text;
}
