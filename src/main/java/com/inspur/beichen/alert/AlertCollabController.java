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

    public record ActionRequest(String rule, String host, String instance, Long startsAt,
                                String assignee, String reason, String comment) {
    }

    private final AckStore acks;
    private final NodeRegistry nodes;

    public AlertCollabController(AckStore acks, NodeRegistry nodes) {
        this.acks = acks;
        this.nodes = nodes;
    }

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

    private String groupOf(String host) {
        return nodes.get(host).map(n -> n.group == null ? "" : n.group).orElse("");
    }

    private static String actor(AuthPrincipal principal) {
        return principal == null || principal.username() == null
                || principal.username().isBlank() ? "anonymous" : principal.username();
    }

    private static ResponseEntity<?> ok(AckInfo info) {
        return ResponseEntity.ok(Map.of("status", "ok", "ack", info));
    }
}
