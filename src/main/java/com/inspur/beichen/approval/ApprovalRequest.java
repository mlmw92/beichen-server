package com.inspur.beichen.approval;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一条审批单：自带完整动作，批准后据此执行，不再要求申请人二次操作。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class ApprovalRequest {

    public String id;
    /** 入口标识（defense / ops:write / system:upgrade …）。 */
    public String kind;
    /** 真正的 ops 动作名；非 ops 入口为空。 */
    public String opsKind;
    public String node;
    public List<String> nodes;
    public Map<String, String> params;
    public Map<String, String> extra;
    public String title;

    public String state;
    public String requester;
    public String requesterIP;
    public String reason;
    public long createdAt;
    public long expireAt;

    public String decidedBy;
    public long decidedAt;
    public String decision;

    public long executedAt;
    public String taskId;
    public String message;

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
