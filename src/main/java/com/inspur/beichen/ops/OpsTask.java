package com.inspur.beichen.ops;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
    /** 文件分发任务的文件元信息快照（不含内容），内容被淘汰后仍可查当时分发的是哪个文件。 */
    public OpsFileRecord file;
    /** 文件分发内容：仅在领取时注入下发副本，不写入任务存储。 */
    @JsonIgnore
    public OpsFileBlob fileBlob;
}
