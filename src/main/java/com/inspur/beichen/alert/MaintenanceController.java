package com.inspur.beichen.alert;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 全局维护窗口：窗口内告警照常记录，但跳过外部通知。
 * 权限点与 Go 版一致（silence:read / silence:write）。
 */
@RestController
public class MaintenanceController {

    /** 维护窗口存储。 */
    private final MaintenanceStore store;

    /** 创建 MaintenanceController 实例，接收MaintenanceStore。 */
    public MaintenanceController(MaintenanceStore store) {
        this.store = store;
    }

    /** 读取维护窗口。 */
    @GetMapping("/api/v1/maintenance")
    @RequirePermission("silence:read")
    public MaintenanceWindow get() {
        return store.get();
    }

    /** 保存维护窗口（启用时校验时间范围）。 */
    @PutMapping("/api/v1/maintenance")
    @RequirePermission("silence:write")
    public ResponseEntity<?> put(@RequestBody(required = false) MaintenanceWindow window) {
        if (window == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体不能为空"));
        }
        if (window.enabled() && (window.start() <= 0 || window.end() <= window.start())) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "启用维护窗口时必须满足 end > start"));
        }
        store.set(window);
        return ResponseEntity.ok(window);
    }
}
