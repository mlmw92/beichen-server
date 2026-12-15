package com.inspur.beichen.approval;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一条审批单：自带完整动作，批准后据此执行，不再要求申请人二次操作。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class ApprovalRequest {

    /** 审批单 ID（ap-<序号>）。 */
    public String id;
    /** 入口标识（defense / ops:write / system:upgrade …）。 */
    public String kind;
    /** 真正的 ops 动作名；非 ops 入口为空。 */
    public String opsKind;
    /** 单节点目标（系统级动作可空）。 */
    public String node;
    /** 批量目标节点列表。 */
    public List<String> nodes;
    /** 动作参数。 */
    public Map<String, String> params;
    /** 入口附加信息（如 action、version）。 */
    public Map<String, String> extra;
    /** 审批单标题。 */
    public String title;

    /** 状态（pending/approved/executed/failed/rejected/cancelled/expired）。 */
    public String state;
    /** 申请人用户名。 */
    public String requester;
    /** 申请人 IP。 */
    public String requesterIP;
    /** 申请理由。 */
    public String reason;
    /** 创建时间。 */
    public long createdAt;
    /** 过期时间。 */
    public long expireAt;

    /** 审批人用户名。 */
    public String decidedBy;
    /** 审批时间。 */
    public long decidedAt;
    /** 审批意见。 */
    public String decision;

    /** 执行时间。 */
    public long executedAt;
    /** 批准后生成的任务/批次 ID。 */
    public String taskId;
    /** 执行结果消息。 */
    public String message;

    /** 是否已过期。 */
    public boolean expired(long now) {
        return expireAt > 0 && now >= expireAt;
    }

    /** 批量看 nodes、单条看 node；空表示系统级动作。 */
    public List<String> targets() {
        if (nodes != null && !nodes.isEmpty()) {
            return new ArrayList<>(nodes);
        }
        if (node != null && !node.isEmpty()) {
            return List.of(node);
        }
        return List.of();
    }

    /** 深拷贝审批单（列表与映射独立）。 */
    public ApprovalRequest copy() {
        ApprovalRequest r = new ApprovalRequest();
        r.id = id;
        r.kind = kind;
        r.opsKind = opsKind;
        r.node = node;
        r.nodes = nodes == null ? null : new ArrayList<>(nodes);
        r.params = params == null ? null : new LinkedHashMap<>(params);
        r.extra = extra == null ? null : new LinkedHashMap<>(extra);
        r.title = title;
        r.state = state;
        r.requester = requester;
        r.requesterIP = requesterIP;
        r.reason = reason;
        r.createdAt = createdAt;
        r.expireAt = expireAt;
        r.decidedBy = decidedBy;
        r.decidedAt = decidedAt;
        r.decision = decision;
        r.executedAt = executedAt;
        r.taskId = taskId;
        r.message = message;
        return r;
    }
}
