package com.inspur.beichen.alert;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 抑制规则配置：读取与保存（保存即热生效），权限点 alerts:read / alerts:write。
 */
@RestController
public class InhibitController {

    /** 抑制规则存储。 */
    private final InhibitStore store;

    /** 创建 InhibitController 实例，接收InhibitStore。 */
    public InhibitController(InhibitStore store) {
        this.store = store;
    }

    /** 读取抑制规则列表。 */
    @GetMapping("/api/v1/inhibit")
    @RequirePermission("alerts:read")
    public ResponseEntity<?> get() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rules", store.list());
        return ResponseEntity.ok(body);
    }

    /** 全量保存抑制规则。 */
    @PutMapping("/api/v1/inhibit")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> put(@RequestBody(required = false) List<InhibitRule> rules) {
        if (rules == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体必须是规则数组"));
        }
        store.save(rules);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("count", rules.size());
        return ResponseEntity.ok(body);
    }
}
