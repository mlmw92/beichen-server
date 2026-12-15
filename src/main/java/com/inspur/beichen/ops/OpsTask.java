package com.inspur.beichen.ops;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/** 运维任务记录：指令参数、状态流转时间与执行结果。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OpsTask {
    /** 任务 ID（即指令 ID）。 */
    public String id;
    /** 目标节点主机名。 */
    public String node;
    /** 动作类型。 */
    public String kind;
    /** 归一化后的动作参数。 */
    public Map<String, String> params = new LinkedHashMap<>();
    /** 创建时间。 */
    public long createdAt;
    /** 过期时间（创建后 30 分钟）。 */
    public long expireAt;
    /** 当前状态。 */
    public String state = OpsState.QUEUED;
    /** 状态说明或错误信息。 */
    public String message;
    /** Agent 返回的结构化结果。 */
    public Map<String, String> data;
    /** Agent 返回的 JSON 结果。 */
    public String json;
    /** 操作者用户名。 */
    public String operator;
    /** 操作者 IP。 */
    public String operatorIP;
    /** 下发原因。 */
    public String reason;
    /** 领取下发时间。 */
    public long deliveredAt;
    /** 开始执行时间。 */
    public long runningAt;
    /** 结束时间。 */
    public long doneAt;
    /** 执行耗时（毫秒）。 */
    public long durationMs;
    /** 批量任务批次 ID。 */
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
