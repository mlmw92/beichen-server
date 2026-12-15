package com.inspur.beichen.alert;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 告警协作处置：认领 / 指派 / 关闭 / 重新打开 / 评论。
 *
 * <p>处置键用规则名而非规则 ID（与 Go 版既有确认记录兼容）；处置状态只影响待处理视图，
 * 不改动监控条件的真实 firing 状态。</p>
 */
@RestController
public class AlertCollabController {

    /**
     * 处置操作请求体。
     *
     * @param rule     规则名（处置键使用规则名而非规则 ID）
     * @param host     告警节点
     * @param instance 告警实例
     * @param startsAt 告警开始时间戳，必填且大于 0
     * @param assignee 指派人（仅认领时使用，空则指派给本人）
     * @param reason   关闭原因（仅关闭时使用）
     * @param comment  操作附带评论
     */
    public record ActionRequest(String rule, String host, String instance, Long startsAt,
                                String assignee, String reason, String comment) {
    }

    private final AckStore acks;
    private final NodeRegistry nodes;

    /** 创建 AlertCollabController 实例，接收AckStore、NodeRegistry。 */
    public AlertCollabController(AckStore acks, NodeRegistry nodes) {
        this.acks = acks;
        this.nodes = nodes;
    }

    /**
     * 认领告警（或指派给他人）。
     *
     * @param body      操作请求体
     * @param principal 当前登录身份
     * @return 更新后的处置记录
     */
    @PostMapping("/api/v1/alerts/ack")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> ack(@RequestBody(required = false) ActionRequest body,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                 AuthPrincipal principal) {
        ResponseEntity<?> invalid = validate(body, principal);
        if (invalid != null) {
            return invalid;
        }
        String actor = actor(principal);
        AckInfo info = acks.ack(body.rule(), body.host(), body.instance(), body.startsAt(),
                actor, body.assignee(), body.comment());
        return ok(info);
    }

    /**
     * 关闭告警并记录关闭原因。
     *
     * @param body      操作请求体
     * @param principal 当前登录身份
     * @return 更新后的处置记录
     */
    @PostMapping("/api/v1/alerts/close")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> close(@RequestBody(required = false) ActionRequest body,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal) {
        ResponseEntity<?> invalid = validate(body, principal);
        if (invalid != null) {
            return invalid;
        }
        AckInfo info = acks.close(body.rule(), body.host(), body.instance(), body.startsAt(),
                actor(principal), body.reason(), body.comment());
        return ok(info);
    }

    /**
     * 重新打开告警，回到待处理状态。
     *
     * @param body      操作请求体
     * @param principal 当前登录身份
     * @return 更新后的处置记录
     */
    @PostMapping("/api/v1/alerts/reopen")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> reopen(@RequestBody(required = false) ActionRequest body,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        ResponseEntity<?> invalid = validate(body, principal);
        if (invalid != null) {
            return invalid;
        }
        AckInfo info = acks.reopen(body.rule(), body.host(), body.instance(), body.startsAt(),
                actor(principal), body.comment());
        return ok(info);
    }

    /**
     * 追加评论（不改变处置状态），空评论返回 400。
     *
     * @param body      操作请求体
     * @param principal 当前登录身份
     * @return 更新后的处置记录
     */
    @PostMapping("/api/v1/alerts/comment")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> comment(@RequestBody(required = false) ActionRequest body,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        ResponseEntity<?> invalid = validate(body, principal);
        if (invalid != null) {
            return invalid;
        }
        try {
            AckInfo info = acks.comment(body.rule(), body.host(), body.instance(), body.startsAt(),
                    actor(principal), body.comment());
            return ok(info);
        } catch (AckStore.EmptyCommentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** 返回全部处置记录；受限身份只看得到范围内节点的记录。 */
    @GetMapping("/api/v1/alerts/acks")
    @RequirePermission("alerts:read")
    public Map<String, Object> acks(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
            AuthPrincipal principal) {
        Map<String, AckInfo> all = acks.map();
        if (principal != null && !principal.isGlobal()) {
            all.entrySet().removeIf(e -> {
                String[] parts = e.getKey().split("\\|", 3);
                return parts.length < 2 || !principal.canAccessGroup(groupOf(parts[1]));
            });
        }
        return Map.of("acks", all);
    }

    /** 校验必填项与资源范围；返回 null 表示通过。 */
    private ResponseEntity<?> validate(ActionRequest body, AuthPrincipal principal) {
        if (body == null || body.rule() == null || body.rule().isBlank()
                || body.host() == null || body.host().isBlank()
                || body.startsAt() == null || body.startsAt() <= 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "rule、host、startsAt 为必填项"));
        }
        if (principal != null && !principal.isGlobal()) {
            String group = groupOf(body.host());
            if (!principal.canAccessGroup(group)) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("error", "无权访问该节点分组");
                error.put("permission", "alerts:write");
                error.put("group", group);
                return ResponseEntity.status(403).body(error);
            }
        }
        return null;
    }

    /** 查询主机所属节点分组，未知节点返回空字符串。 */
    private String groupOf(String host) {
        return nodes.get(host).map(n -> n.group == null ? "" : n.group).orElse("");
    }

    /** 取操作人用户名，未登录或空用户名记为 anonymous。 */
    private static String actor(AuthPrincipal principal) {
        return principal == null || principal.username() == null
                || principal.username().isBlank() ? "anonymous" : principal.username();
    }

    /** 统一成功响应：status=ok 并携带最新处置记录。 */
    private static ResponseEntity<?> ok(AckInfo info) {
        return ResponseEntity.ok(Map.of("status", "ok", "ack", info));
    }
}
