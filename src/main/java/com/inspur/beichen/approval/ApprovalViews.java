package com.inspur.beichen.approval;

import java.util.LinkedHashMap;
import java.util.Map;

/** 审批单对外形状，统一给列表、详情与 202 响应使用。 */
public final class ApprovalViews {

    /** 工具类，禁止实例化。 */
    private ApprovalViews() {
    }

    /** 构造审批单对外视图；超时的 pending 显示为 expired，并附带 mine 标记。 */
    public static Map<String, Object> view(ApprovalRequest req, String currentUser, long now) {
        Map<String, Object> out = new LinkedHashMap<>();
        String state = req.state;
        if (ApprovalStore.STATE_PENDING.equals(state) && req.expired(now)) {
            state = ApprovalStore.STATE_EXPIRED;
        }
        out.put("id", req.id);
        out.put("kind", req.kind);
        out.put("opsKind", req.opsKind);
        out.put("title", req.title);
        out.put("node", req.node);
        out.put("nodes", req.nodes == null ? null : req.nodes);
        out.put("params", req.params == null ? Map.of() : req.params);
        out.put("extra", req.extra == null ? Map.of() : req.extra);
        out.put("state", state);
        out.put("terminal", ApprovalStore.terminal(state));
        out.put("requester", req.requester);
        out.put("requesterIP", req.requesterIP);
        out.put("reason", req.reason);
        out.put("createdAt", req.createdAt);
        out.put("expireAt", req.expireAt);
        out.put("decidedBy", req.decidedBy);
        out.put("decidedAt", req.decidedAt);
        out.put("decision", req.decision);
        out.put("executedAt", req.executedAt);
        out.put("taskId", req.taskId);
        out.put("message", req.message);
        out.put("mine", currentUser != null && currentUser.equals(req.requester));
        return out;
    }
}
