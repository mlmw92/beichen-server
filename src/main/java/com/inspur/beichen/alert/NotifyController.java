package com.inspur.beichen.alert;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通知渠道配置：读取脱敏、保存热生效、发送测试邮件。
 * 权限点与 Go 版一致（notify:read / notify:write）。
 */
@RestController
public class NotifyController {

    /** 通知配置存储。 */
    private final NotifyStore store;
    /** 通知发送器。 */
    private final Notifier notifier;

    /** 创建 NotifyController 实例，接收NotifyStore、Notifier。 */
    public NotifyController(NotifyStore store, Notifier notifier) {
        this.store = store;
        this.notifier = notifier;
    }

    /** 读取脱敏后的通知配置。 */
    @GetMapping("/api/v1/notify")
    @RequirePermission("notify:read")
    public NotifyConfig get() {
        return store.get().masked();
    }

    /** 保存通知配置并立即生效。 */
    @PutMapping("/api/v1/notify")
    @RequirePermission("notify:write")
    public Map<String, String> put(@RequestBody NotifyConfig body,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal) {
        store.save(body, principal == null ? "anonymous" : principal.username());
        return Map.of("message", "已保存并生效");
    }

    /** 发送测试邮件并返回结果。 */
    @PostMapping("/api/v1/notify/test")
    @RequirePermission("notify:write")
    public Map<String, Object> test() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            notifier.sendTestEmail();
            result.put("ok", true);
            result.put("message", "测试邮件发送成功，请检查收件箱（含垃圾邮件）");
        } catch (Exception e) {
            result.put("ok", false);
            result.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return result;
    }
}
