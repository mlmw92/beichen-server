package com.inspur.beichen.host;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 中间件监控页面展示哪些类型（空清单 = 全部展示）。
 * 配置文档与 Go 版同命名空间、同信封格式（yaml + base64 明文），两版可互相读取。
 */
@RestController
public class MiddlewareViewController {

    static final String NAMESPACE = "middleware_view";

    private final ConfigDocumentStore documents;
    private final YAMLMapper yaml = YAMLMapper.builder().build();

    public MiddlewareViewController(ConfigDocumentStore documents) {
        this.documents = documents;
    }

    @GetMapping("/api/v1/middleware/view-config")
    @RequirePermission("middleware:read")
    public Map<String, Object> get() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", MiddlewareTypes.keys());
        body.put("labels", MiddlewareTypes.labels());
        body.put("enabled", loadEnabled());
        return body;
    }

    @PutMapping("/api/v1/middleware/view-config")
    @PostMapping("/api/v1/middleware/view-config")
    @RequirePermission("system:config")
    public ResponseEntity<?> save(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败"));
        }
        List<String> enabled = new ArrayList<>();
        Object raw = body.get("enabled");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                // 过滤未知类型，防止前端状态与注册表漂移后写入脏数据
                if (item instanceof String key && MiddlewareTypes.known(key)) {
                    enabled.add(key);
                }
            }
        }
        try {
            saveEnabled(enabled);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", "保存失败：" + e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("ok", true, "enabled", enabled));
    }

    private List<String> loadEnabled() {
        try {
            byte[] data = persister().load();
            if (data == null) {
                return null;
            }
            ViewDoc doc = yaml.readValue(data, ViewDoc.class);
            return doc == null || doc.enabled() == null ? null : doc.enabled();
        } catch (Exception e) {
            return null;
        }
    }

    private void saveEnabled(List<String> enabled) throws Exception {
        persister().save(yaml.writeValueAsBytes(new ViewDoc(enabled)), "system");
    }

    /** 明文存储（key=null），与 Go 版 docs.plain(nsMWView) 一致。 */
    private ConfigDocumentPersister persister() {
        return new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
    }

    record ViewDoc(List<String> enabled) {
    }
}
