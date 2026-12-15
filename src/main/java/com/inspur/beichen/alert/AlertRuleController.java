package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警规则 CRUD、模板、导入导出与 PromQL 试运行。
 * 路径、权限点与 Go 版保持一致，前端可原样切换后端。
 */
@RestController
public class AlertRuleController {

    /** PromQL 试运行最多回传的序列数：试运行是给人看的，全量返回只会让弹窗卡住。 */
    static final int PREVIEW_LIMIT = 20;

    /** 导出文件名使用的时间戳格式。 */
    private static final DateTimeFormatter EXPORT_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /**
     * 规则导入请求体。
     *
     * @param rules   待导入的规则列表
     * @param replace 是否替换已有同 ID 规则（true 更新，false 跳过或新建）
     */
    public record ImportRequest(List<AlertRule> rules, Boolean replace) {
    }

    /** 规则存储。 */
    private final RuleStore store;
    /** 时序库查询客户端，用于 PromQL 校验与试运行。 */
    private final VmQueryClient vm;
    /** JSON 序列化器。 */
    private final ObjectMapper json = new ObjectMapper();

    /** 创建 AlertRuleController 实例，接收RuleStore、VmQueryClient。 */
    public AlertRuleController(RuleStore store, VmQueryClient vm) {
        this.store = store;
        this.vm = vm;
    }

    /** 列出全部规则。 */
    @GetMapping("/api/v1/rules")
    @RequirePermission("alerts:read")
    public Map<String, Object> list() {
        return Map.of("rules", store.list());
    }

    /** 返回内置规则模板列表。 */
    @GetMapping("/api/v1/rules/templates")
    @RequirePermission("alerts:read")
    public Map<String, Object> templates() {
        return Map.of("templates", AlertTemplates.defaults());
    }

    /** 新建规则：校验字段与 PromQL 后生成 ID 落库。 */
    @PostMapping("/api/v1/rules")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> create(@RequestBody(required = false) AlertRule rule) {
        if (rule == null) {
            return badRequest("invalid body");
        }
        try {
            RuleStore.validate(rule);
            validatePromQL(rule);
        } catch (RuntimeException e) {
            return badRequest(e.getMessage());
        }
        AlertRule created = store.create(rule.withId(""));
        return ResponseEntity.ok(created);
    }

    /** 更新指定规则；不存在返回 404。 */
    @PutMapping("/api/v1/rules/{id}")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> update(@PathVariable String id, @RequestBody(required = false) AlertRule rule) {
        if (rule == null) {
            return badRequest("invalid body");
        }
        try {
            RuleStore.validate(rule);
            validatePromQL(rule);
        } catch (RuntimeException e) {
            return badRequest(e.getMessage());
        }
        try {
            store.update(rule.withId(id));
        } catch (RuleStore.NotFoundException e) {
            return notFound();
        }
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /** 切换规则的启用/停用状态。 */
    @PostMapping("/api/v1/rules/{id}/toggle")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> toggle(@PathVariable String id) {
        AlertRule rule = store.get(id).orElse(null);
        if (rule == null) {
            return notFound();
        }
        AlertRule updated = rule.withEnabled(!rule.enabled());
        store.update(updated);
        return ResponseEntity.ok(store.get(id).orElse(updated));
    }

    /**
     * 设置或取消规则静默。
     * 请求体含 silenced（是否静默）与可选的 silenceUntil（截止时间戳）；
     * 开启静默且未提供有效截止时间时沿用规则原值。
     */
    @PostMapping("/api/v1/rules/{id}/toggle-silence")
    @RequirePermission("silence:write")
    public ResponseEntity<?> toggleSilence(@PathVariable String id,
                                           @RequestBody(required = false) Map<String, Object> body) {
        AlertRule rule = store.get(id).orElse(null);
        if (rule == null) {
            return notFound();
        }
        boolean silenced = body != null && Boolean.TRUE.equals(body.get("silenced"));
        Long until = null;
        Object raw = body == null ? null : body.get("silenceUntil");
        if (raw instanceof Number n && n.longValue() > 0) {
            until = n.longValue();
        } else if (!silenced) {
            until = null;
        } else {
            until = rule.silenceUntil();
        }
        AlertRule updated = rule.withSilence(silenced, until);
        store.update(updated);
        return ResponseEntity.ok(store.get(id).orElse(updated));
    }

    /** 删除指定规则；不存在返回 404。 */
    @DeleteMapping("/api/v1/rules/{id}")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> delete(@PathVariable String id) {
        try {
            store.delete(id);
        } catch (RuleStore.NotFoundException e) {
            return notFound();
        }
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /** 批量导入规则，返回新建与更新数量；空列表直接返回 0/0。 */
    @PostMapping("/api/v1/rules/import")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> importRules(@RequestBody(required = false) ImportRequest body) {
        if (body == null) {
            return badRequest("请求体解析失败");
        }
        List<AlertRule> rules = body.rules() == null ? List.of() : body.rules();
        if (rules.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("status", "ok");
            empty.put("created", 0);
            empty.put("updated", 0);
            return ResponseEntity.ok(empty);
        }
        RuleStore.ImportResult result;
        try {
            result = store.importRules(rules, Boolean.TRUE.equals(body.replace()));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("created", result.created());
        out.put("updated", result.updated());
        return ResponseEntity.ok(out);
    }

    /** 导出全部规则为 JSON 文件（浏览器下载），信封与 Go 版一致。 */
    @GetMapping("/api/v1/rules/export")
    @RequirePermission("alerts:read")
    public ResponseEntity<byte[]> export() {
        String rulesJson;
        try {
            rulesJson = json.writerWithDefaultPrettyPrinter().writeValueAsString(store.list());
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
        // 与 Go json.MarshalIndent 一致：两空格缩进、字段名后紧跟 ": "。
        String text = "{\n  \"version\": 1,\n  \"kind\": \"yingzhao-alert-rules\",\n  \"rules\": "
                + rulesJson + "\n}";
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        String ts = LocalDateTime.now().format(EXPORT_TS);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"alert-rules-" + ts + ".json\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(data);
    }

    /** PromQL 试运行：用一次真实查询校验表达式，并回传前若干条序列供人工判断。 */
    @PostMapping("/api/v1/rules/promql/preview")
    @RequirePermission("alerts:write")
    public ResponseEntity<?> preview(@RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("expr");
        String expr = raw instanceof String s ? s : "";
        if (expr.trim().isEmpty()) {
            return badRequest("表达式不能为空");
        }
        List<Series> series;
        try {
            series = vm.queryExpr(expr);
        } catch (RuntimeException e) {
            return badRequest(e.getMessage());
        }
        int limit = Math.min(series.size(), PREVIEW_LIMIT);
        List<Map<String, Object>> items = new ArrayList<>(limit);
        for (Series s : series.subList(0, limit)) {
            double value = 0;
            List<Point> points = s.points();
            if (points != null && !points.isEmpty()) {
                value = points.get(points.size() - 1).value();
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("labels", s.labels());
            item.put("value", value);
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", series.size());
        out.put("truncated", series.size() > PREVIEW_LIMIT);
        out.put("series", items);
        return ResponseEntity.ok(out);
    }

    /** PromQL 规则保存前先用真实查询校验表达式可执行。 */
    private void validatePromQL(AlertRule rule) {
        if (AlertRule.TYPE_PROMQL.equals(rule.type())) {
            vm.queryExpr(rule.expr());
        }
    }

    /** 构造 400 错误响应。 */
    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }

    /** 构造 404 错误响应。 */
    private static ResponseEntity<?> notFound() {
        return ResponseEntity.status(404).body(Map.of("error", "rule not found"));
    }
}
