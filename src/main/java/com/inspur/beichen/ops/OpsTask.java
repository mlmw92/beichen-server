package com.inspur.beichen.ops;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class OpsTask {
    public String id;
    public String node;
    public String kind;
    public Map<String, String> params = new LinkedHashMap<>();
    public long createdAt;
    public long expireAt;
    public String state = OpsState.QUEUED;
    public String message;
    public Map<String, String> data;
    public String json;
    public String operator;
    public String operatorIP;
    public String reason;
    public long deliveredAt;
    public long runningAt;
    public long doneAt;
    public long durationMs;
    public String batchId;
    /** 仅用于响应展示，不写入任务存储。 */
    public String title;
    /** 仅用于响应展示，不写入任务存储。 */
    public Boolean readOnly;
}
