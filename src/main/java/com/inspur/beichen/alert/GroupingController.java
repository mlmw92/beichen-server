package com.inspur.beichen.alert;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 告警分组与风暴收敛配置：保存即热生效，权限点 alerts:read / alerts:write。
 */
@RestController
public class GroupingController {

    /** 分组配置存储。 */
    private final GroupingStore store;

    /** 创建 GroupingController 实例，接收GroupingStore。 */
    public GroupingController(GroupingStore store) {
        this.store = store;
    }

    /** 读取分组配置。 */
    @GetMapping("/api/v1/grouping")
    @RequirePermission("alerts:read")
    public ResponseEntity<?> get() {
        return ResponseEntity.ok(store.get());
    }

    /** 保存分组配置。 */
    @PutMapping("/api/v1/grouping")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> put(@RequestBody(required = false) GroupingConfig body) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体不能为空"));
        }
        store.save(body);
        return ResponseEntity.ok(Map.of("status", "ok", "config", store.get()));
    }
}
