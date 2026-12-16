package com.inspur.beichen.retention;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 数据保留策略接口：查看现状、保存策略与立即清理（读写均需 system:config 权限）。 */
@RestController
public class RetentionController {

    /** 数据保留管理器。 */
    private final RetentionManager manager;
    /** 请求体 JSON 解析器。 */
    private final ObjectMapper om = new ObjectMapper();

    /** 注入数据保留管理器。 */
    public RetentionController(RetentionManager manager) {
        this.manager = manager;
    }

    /** GET /api/v1/system/retention：返回保留策略与各类数据现状（含时序库只读探测）。 */
    @GetMapping("/api/v1/system/retention")
    @RequirePermission("system:config")
    public RetentionManager.Status get() {
        return manager.status();
    }

    /**
     * PUT /api/v1/system/retention：保存保留策略并热生效。
     * 请求体解析失败返回 400「请求体解析失败: ...」，保存失败返回 500「保存失败: ...」。
     */
    @PutMapping("/api/v1/system/retention")
    @RequirePermission("system:config")
    public ResponseEntity<?> save(@RequestBody(required = false) String body) {
        RetentionConfig cfg;
        try {
            cfg = om.readValue(body == null ? "" : body, RetentionConfig.class);
            if (cfg == null) {
                throw new IllegalArgumentException("空请求体");
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("请求体解析失败: " + e.getMessage(), e);
        }
        try {
            manager.save(cfg);
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return ResponseEntity.status(500).body(Map.of("error", "保存失败: " + msg));
        }
        return ResponseEntity.ok(manager.status());
    }

    /** POST /api/v1/system/retention/cleanup：按当前策略立即清理一次，返回各项删除数量。 */
    @PostMapping("/api/v1/system/retention/cleanup")
    @RequirePermission("system:config")
    public RetentionManager.CleanupResult cleanup() {
        return manager.cleanupNow();
    }
}
