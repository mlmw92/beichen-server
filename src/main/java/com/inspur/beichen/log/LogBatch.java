package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

/** Agent 批量上报的日志批次。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class LogBatch {
    /** 节点主机名。 */
    public String node;
    /** 节点分组。 */
    public String group;
    /** 日志来源名（如 syslog/nginx）。 */
    public String source;
    /** 日志行列表。 */
    public List<LogLine> lines = new ArrayList<>();
    /** 容器身份（K8s 日志才有）。 */
    public LogOrigin origin;
}
