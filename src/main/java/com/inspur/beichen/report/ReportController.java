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
    /** 报告下载响应的 HTML 媒体类型（UTF-8）。 */
    private static final MediaType HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);

    /** 报告生成器。 */
    private final ReportGenerator generator;
    /** 周期报告调度器（可为 null，表示未启用）。 */
    private final ReportScheduler scheduler;
    /** 节点注册表，用于按登录身份折算可见范围。 */
    private final NodeRegistry nodes;

    /** 创建 ReportController 实例，接收ReportGenerator、ReportScheduler、NodeRegistry。 */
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
        /** 报告类型。 */
        public String type;
        /** 选中的章节 ID 列表。 */
        public List<String> sections;

        /** 无参构造，供反序列化使用。 */
        public GenerateRequest() {
        }

        /** 构造生成请求。 */
        public GenerateRequest(String type, List<String> sections) {
            this.type = type;
            this.sections = sections;
        }
    }

    /**
     * 生成巡检报告。
     *
     * @param req       生成请求（类型与章节）
     * @param principal 当前登录身份，用于折算资源范围
     * @return 报告 ID；生成失败返回 500
     */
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

    /**
     * 下载指定报告 HTML；校验 ID 防止路径穿越，不存在返回 404。
     *
     * @param id 报告 ID
     * @return HTML 内容
     */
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

    /** 列出历史报告。 */
    @GetMapping("/api/v1/report/history")
    @RequirePermission("report:read")
    public ResponseEntity<?> history() {
        return ResponseEntity.ok(Map.of("reports", generator.history()));
    }

    /** 删除指定历史报告；ID 非法返回 400，删除失败返回 500。 */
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

    /** 查询报告调度状态；调度未启用返回 503。 */
    @GetMapping("/api/v1/report/schedule")
    @RequirePermission("report:read")
    public ResponseEntity<?> scheduleStatus() {
        if (scheduler == null) {
            return scheduleDisabled();
        }
        return ResponseEntity.ok(scheduler.status());
    }

    /**
     * 保存报告调度配置；范围、章节与保存人由服务端按当前身份强制覆盖。
     *
     * @param body      调度配置
     * @param principal 当前登录身份
     * @return 最新调度状态
     */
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

    /**
     * 立即执行一次周期报告；执行出错返回 502 并携带运行记录与错误信息。
     *
     * @param principal 当前登录身份，用于折算范围与记录执行者
     * @return 本次运行结果
     */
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

    /** 调度未启用时的统一 503 响应。 */
    private static ResponseEntity<?> scheduleDisabled() {
        return ResponseEntity.status(503).body(Map.of("error", "报告调度未启用"));
    }

    /** 请求体 JSON 解析失败时返回 400，调度接口使用中文提示。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> invalidJson(HttpServletRequest request) {
        String uri = request == null ? "" : request.getRequestURI();
        String msg = uri != null && uri.endsWith("/schedule") ? "请求体解析失败" : "invalid request body";
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }
}
