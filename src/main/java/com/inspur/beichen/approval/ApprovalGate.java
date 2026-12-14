package com.inspur.beichen.approval;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 高风险动作共用的审批拦截点：需要审批就登记审批单、返回 202，调用方必须立即 return。
 *
 * <p>返回 202 而不是 201 是正确性的一部分：界面据此显示“已提交审批”而不是“已下发”。</p>
 */
public class ApprovalGate {

    private static final Logger LOG = LoggerFactory.getLogger(ApprovalGate.class);

    private final ApprovalStore store;
    private final ApprovalConfigStore configStore;
    private final AuditStore audit;

    public ApprovalGate(ApprovalStore store, ApprovalConfigStore configStore, AuditStore audit) {
        this.store = store;
        this.configStore = configStore;
        this.audit = audit;
    }

    public boolean needsApproval(String entry, String opsKind, boolean readOnly) {
        if (store == null || configStore == null) {
            return false;
        }
        ApprovalConfig cfg = configStore.get();
        if (opsKind != null && !opsKind.isEmpty() && ApprovalConfig.ENTRY_OPS_WRITE.equals(entry)) {
            return cfg.requiresApproval(opsKind, readOnly);
        }
        return cfg.requiresApproval(entry, readOnly);
    }

    /**
     * 需要审批时返回 202 响应；不需要时返回 {@code null}，调用方继续原动作。
     */
    public ResponseEntity<?> check(HttpServletRequest request, AuthPrincipal principal,
                                   String entry, String opsKind, boolean readOnly,
                                   ApprovalRequest req) {
        if (!needsApproval(entry, opsKind, readOnly)) {
            return null;
        }
        req.kind = entry;
        if (ApprovalConfig.ENTRY_OPS_WRITE.equals(entry)) {
            req.opsKind = opsKind;
        }
        req.requester = principal == null || principal.username() == null ? "" : principal.username();
        req.requesterIP = clientIP(request);
        if (req.title == null || req.title.isEmpty()) {
            req.title = entry;
        }
        ApprovalConfig cfg = configStore.get();
        ApprovalRequest saved = store.create(req, cfg.ttlMillis());

        if (audit != null) {
            try {
                AuditEvent e = new AuditEvent();
                e.user = saved.requester;
                e.method = request == null ? "POST" : request.getMethod();
                e.path = request == null ? "" : request.getRequestURI();
                e.status = 202;
                e.remoteIP = saved.requesterIP;
                e.succeeded = true;
                e.category = "approval";
                e.action = "create:" + saved.kind;
                e.detail = "提交审批 " + saved.id + "（" + saved.title + "）：" + targetsText(saved)
                        + reasonText(saved.reason);
                audit.record(e);
            } catch (RuntimeException ignored) {
                // 审计失败不阻断审批单登记
            }
        }
        LOG.info("已提交审批: id={}, kind={}, requester={}, targets={}",
                saved.id, saved.kind, saved.requester, String.join(",", saved.targets()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pending", true);
        body.put("approval", ApprovalViews.view(saved, saved.requester, System.currentTimeMillis()));
        body.put("message", "已提交审批：本动作**尚未下发**，需另一位具备相应权限的同事批准后才会执行");
        return ResponseEntity.status(202).body(body);
    }

    public static String targetsText(ApprovalRequest req) {
        List<String> targets = req.targets();
        if (targets.isEmpty()) {
            return "系统级动作";
        }
        if (targets.size() > 5) {
            return targets.size() + " 个节点（" + String.join(",", targets.subList(0, 5)) + " 等）";
        }
        return String.join(",", targets);
    }

    public static String reasonText(String reason) {
        return reason == null || reason.isEmpty() ? "" : "，理由：" + reason;
    }

    /** 只信任 RemoteAddr，去掉可能的端口；与防御/审计链路口径一致。 */
    public static String clientIP(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String addr = request.getRemoteAddr();
        if (addr == null) {
            return "";
        }
        addr = addr.strip();
        if (addr.startsWith("[")) {
            int end = addr.indexOf(']');
            if (end > 0 && end + 1 < addr.length() && addr.charAt(end + 1) == ':') {
                return addr.substring(1, end);
            }
        }
        int colon = addr.lastIndexOf(':');
        if (colon > 0 && addr.indexOf(':') == colon && colon < addr.length() - 1) {
            return addr.substring(0, colon);
        }
        return addr;
    }
}
