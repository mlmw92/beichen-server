package com.inspur.beichen.report;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 巡检报告接口：生成、下载、历史、删除与周期化调度。
 *
 * <p>范围与权限跳过一律按当前登录身份折算，请求体里携带的范围字段会被覆盖。</p>
 */
@RestController
public class ReportController {

    private static final Logger LOG = LoggerFactory.getLogger(ReportController.class);
    private static final MediaType HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);

    private final ReportGenerator generator;
    private final ReportScheduler scheduler;
    private final NodeRegistry nodes;

    public ReportController(ReportGenerator generator, ReportScheduler scheduler, NodeRegistry nodes) {
        this.generator = generator;
        this.scheduler = scheduler;
        this.nodes = nodes;
        if (generator != null && nodes != null) {
            generator.setNodeRegistry(nodes);
        }
    }

    /** 报告生成请求体：sections 省略或为空 = 全选（默认全开）。 */
    public static class GenerateRequest {
        public String type;
        public List<String> sections;

        public GenerateRequest() {
        }

        public GenerateRequest(String type, List<String> sections) {
            this.type = type;
            this.sections = sections;
        }
    }

    @PostMapping("/api/v1/report/generate")
    @RequirePermission("report:export")
    public ResponseEntity<?> generate(@RequestBody(required = false) GenerateRequest req,
                                      @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                      AuthPrincipal principal) {
        if (req == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid request body"));
        }
        List<String> sections;
        try {
            sections = ReportSections.normalize(req.sections);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        ScopeResolution res = ReportScope.forPrincipal(principal, nodes);
        String actor = principal == null ? "" : principal.username();
        try {
            String id = generator.generateWith(new GenerateOptions(
                    req.type, sections, res.scope(), res.skipped(), actor));
            return ResponseEntity.ok(Map.of("id", id));
        } catch (RuntimeException e) {
            LOG.error("生成巡检报告失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error",
                    e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    @GetMapping("/api/v1/report/download")
    @RequirePermission("report:export")
    public ResponseEntity<?> download(@RequestParam(value = "id", required = false) String id) {
        if (id == null || id.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing id"));
        }
        if (id.contains("/") || id.contains("\\") || id.contains("..")) {
            return ResponseEntity.badRequest().body(Map.of("error", "非法报告 ID: \"" + id + "\""));
        }
        String html;
        try {
            html = generator.getHtml(id);
        } catch (RuntimeException e) {
            return ResponseEntity.status(404).body(Map.of("error", "report not found"));
        }
        return ResponseEntity.ok().contentType(HTML_UTF8).body(html);
    }

    @GetMapping("/api/v1/report/history")
    @RequirePermission("report:read")
    public ResponseEntity<?> history() {
        return ResponseEntity.ok(Map.of("reports", generator.history()));
    }

    @DeleteMapping("/api/v1/report/history/{id}")
    @RequirePermission("report:export")
    public ResponseEntity<?> deleteReport(@PathVariable("id") String id) {
        if (id == null || id.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing id"));
        }
        try {
            generator.delete(id);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            LOG.error("删除巡检报告失败: id={}", id, e);
            return ResponseEntity.internalServerError().body(Map.of("error",
                    e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    @GetMapping("/api/v1/report/schedule")
    @RequirePermission("report:read")
    public ResponseEntity<?> scheduleStatus() {
        if (scheduler == null) {
            return scheduleDisabled();
        }
        return ResponseEntity.ok(scheduler.status());
    }

    @PutMapping("/api/v1/report/schedule")
    @RequirePermission("report:export")
    public ResponseEntity<?> saveSchedule(@RequestBody(required = false) ReportScheduleConfig body,
                                          @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                          AuthPrincipal principal) {
        if (scheduler == null) {
            return scheduleDisabled();
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败"));
        }
        ScopeResolution res = ReportScope.forPrincipal(principal, nodes);
        List<String> sections;
        try {
            sections = ReportSections.normalize(body.sections);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        // 范围只能由服务端按身份折算：请求体里带的 scope 一律覆盖掉。
        body.scope = res.scope();
        body.sections = sections;
        body.savedBy = principal == null ? "" : principal.username();
        try {
            scheduler.save(body);
        } catch (RuntimeException e) {
            LOG.error("保存报告调度配置失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error", "保存报告调度配置失败"));
        }
        return ResponseEntity.ok(scheduler.status());
    }

    @PostMapping("/api/v1/report/schedule/run")
    @RequirePermission("report:export")
    public ResponseEntity<?> runSchedule(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal) {
        if (scheduler == null) {
            return scheduleDisabled();
        }
        String actor = principal == null ? "" : principal.username();
        ScopeResolution res = ReportScope.forPrincipal(principal, nodes);
        ReportScheduleRun run = scheduler.runNow(actor, true, res);
        if (run.error != null && !run.error.isEmpty()) {
            return ResponseEntity.status(502).body(Map.of("run", run, "error", run.error));
        }
        return ResponseEntity.ok(run);
    }

    private static ResponseEntity<?> scheduleDisabled() {
        return ResponseEntity.status(503).body(Map.of("error", "报告调度未启用"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> invalidJson(HttpServletRequest request) {
        String uri = request == null ? "" : request.getRequestURI();
        String msg = uri != null && uri.endsWith("/schedule") ? "请求体解析失败" : "invalid request body";
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }
}
