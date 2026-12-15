package com.inspur.beichen.alert;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 告警事件管道配置与保存前试算；权限点沿用 alerts:read / alerts:write。 */
@RestController
public class PipelineController {

    /** 管道配置存储。 */
    private final PipelineStore store;

    /** 创建 PipelineController 实例，接收PipelineStore。 */
    public PipelineController(PipelineStore store) {
        this.store = store;
    }

    /** 读取管道配置。 */
    @GetMapping("/api/v1/alert-pipeline")
    @RequirePermission("alerts:read")
    public ResponseEntity<?> get() {
        return ResponseEntity.ok(store.get());
    }

    /** 校验并保存管道配置（校验失败返回 400）。 */
    @PutMapping("/api/v1/alert-pipeline")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> put(@RequestBody(required = false) PipelineConfig body) {
        try {
            store.save(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "配置校验未通过: " + e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("status", "ok", "config", store.get()));
    }

    /** 试算管道：可带待保存配置与自定义事件，返回处理后的事件、标签与渲染消息。 */
    @PostMapping("/api/v1/alert-pipeline/preview")
    @RequirePermission("alerts:read")
    public ResponseEntity<?> preview(@RequestBody(required = false) PipelinePreviewRequest body) {
        PipelinePreviewRequest req = body == null ? new PipelinePreviewRequest() : body;
        AlertEvent source = req.event == null ? sampleEvent() : req.event;
        PipelineStore preview = store;
        if (req.config != null) {
            try {
                preview = PipelineStore.preview(req.config);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body(Map.of("error", "配置校验未通过: " + e.getMessage()));
            }
        }
        AlertEvent applied = preview.apply(source);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("event", applied);
        result.put("labels", applied.labels() == null ? Map.of() : applied.labels());
        result.put("message", preview.renderMessage(applied, req.channel));
        result.put("originalMessage", source.message());
        return ResponseEntity.ok(result);
    }

    /** 构造用于试算的示例告警事件。 */
    private static AlertEvent sampleEvent() {
        return AlertEvent.builder()
                .id("preview-1")
                .ruleId("rule-cpu-usage")
                .ruleName("CPU 使用率过高")
                .node("web-01")
                .nodeIp("10.0.0.11")
                .metric("cpu_usage")
                .value(92.4)
                .operator(">")
                .threshold(90)
                .severity("critical")
                .state(AlertEvent.STATE_FIRING)
                .message("主机 web-01 CPU 使用率 92.40% 超过阈值 90.00%")
                .startsAt(System.currentTimeMillis())
                .labels(Map.of("env", "prod"))
                .build();
    }
}
