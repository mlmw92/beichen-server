package com.inspur.beichen.alert;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 手动触发测试告警：绕过规则评估直接写入事件并派发通知。
 *
 * <p>channel 为空时按当前启用的渠道全部发送；指定渠道时只发给该渠道（未启用则跳过），
 * 与 Go 版 {@code POST /api/v1/alerts/test} 的行为一致。权限点沿用 notify:write。</p>
 */
@RestController
public class AlertTestController {

    /** 告警事件存储。 */
    private final AlertEventStore events;
    /** 通知发送器。 */
    private final Notifier notifier;
    /** 通知配置存储。 */
    private final NotifyStore notifyStore;

    /** 创建 AlertTestController 实例，接收AlertEventStore、Notifier、NotifyStore。 */
    public AlertTestController(AlertEventStore events, Notifier notifier, NotifyStore notifyStore) {
        this.events = events;
        this.notifier = notifier;
        this.notifyStore = notifyStore;
    }

    /** 写入一条测试告警事件并派发通知。 */
    @PostMapping("/api/v1/alerts/test")
    @RequirePermission("notify:write")
    public ResponseEntity<?> test(@RequestParam(required = false) String channel) {
        String selected = channel == null ? "" : channel.trim();
        List<String> channels = selected.isEmpty() ? enabledChannels() : List.of(selected);
        AlertEvent event = AlertEvent.builder()
                .id(AlertEvaluator.genEventId())
                .ruleId("test-rule")
                .ruleName("测试告警")
                .node("manual")
                .metric("test")
                .operator(">=")
                .threshold(0)
                .severity("info")
                .state(AlertEvent.STATE_FIRING)
                .message("这是一条由用户手动触发的测试告警事件，用于验证事件链路与通知渠道")
                .startsAt(System.currentTimeMillis())
                .notify(channels)
                .test(true)
                .build();
        events.add(event);
        Exception error = notifier.dispatchChecked(event);
        if (error != null) {
            return ResponseEntity.ok(Map.of("ok", false,
                    "error", "渠道通知失败: " + error.getMessage(), "event", event));
        }
        return ResponseEntity.ok(Map.of("ok", true, "event", event));
    }

    /** 收集当前已启用的通知渠道。 */
    private List<String> enabledChannels() {
        NotifyConfig cfg = notifyStore.get();
        LinkedHashSet<String> channels = new LinkedHashSet<>();
        if (cfg.email.enabled) {
            channels.add("email");
        }
        if (cfg.webhook.enabled) {
            channels.add("webhook");
        }
        if (cfg.dingtalk.enabled) {
            channels.add("dingtalk");
        }
        if (cfg.feishu.enabled) {
            channels.add("feishu");
        }
        if (cfg.wecom.enabled) {
            channels.add("wecom");
        }
        return new ArrayList<>(channels);
    }
}
