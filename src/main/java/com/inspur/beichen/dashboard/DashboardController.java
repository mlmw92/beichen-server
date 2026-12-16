package com.inspur.beichen.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 自定义仪表盘接口：列表、详情、创建、更新与删除。 */
@RestController
public class DashboardController {

    /** 仪表盘存储。 */
    private final DashboardStore store;

    /** 注入仪表盘存储。 */
    public DashboardController(DashboardStore store) {
        this.store = store;
    }

    /** 返回全部自定义看板（按名称排序）。 */
    @GetMapping("/api/v1/dashboards")
    @RequirePermission("dashboard:read")
    public Map<String, Object> list() {
        return Map.of("dashboards", store.list());
    }

    /** 按 ID 返回单个看板；不存在返回 404。 */
    @GetMapping("/api/v1/dashboards/{id}")
    @RequirePermission("dashboard:read")
    public ResponseEntity<?> get(@PathVariable String id) {
        Dashboard d = store.get(id).orElse(null);
        if (d == null) {
            return ResponseEntity.status(404).body(Map.of("error", "看板不存在"));
        }
        return ResponseEntity.ok(d);
    }

    /** 新建看板（名称不能为空），成功返回 201 与完整看板。 */
    @PostMapping("/api/v1/dashboards")
    @RequirePermission("dashboard:write")
    public ResponseEntity<?> create(@RequestBody(required = false) DashboardRequest req) {
        String name = req == null ? null : req.name;
        List<Dashboard.Panel> panels = req == null ? null : req.panels;
        return ResponseEntity.status(201).body(store.create(name, panels));
    }

    /** 更新看板名称与面板；看板不存在返回 400。 */
    @PutMapping("/api/v1/dashboards/{id}")
    @RequirePermission("dashboard:write")
    public Map<String, Object> update(@PathVariable String id,
                                      @RequestBody(required = false) DashboardRequest req) {
        store.update(id, req == null ? null : req.name, req == null ? null : req.panels);
        return Map.of("status", "ok");
    }

    /** 删除看板；看板不存在返回 400。 */
    @DeleteMapping("/api/v1/dashboards/{id}")
    @RequirePermission("dashboard:write")
    public Map<String, Object> delete(@PathVariable String id) {
        store.delete(id);
        return Map.of("status", "ok");
    }

    /** 新建/更新看板请求体：名称与面板列表。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DashboardRequest {
        /** 看板名称。 */
        public String name;
        /** 面板列表。 */
        public List<Dashboard.Panel> panels;
    }
}
