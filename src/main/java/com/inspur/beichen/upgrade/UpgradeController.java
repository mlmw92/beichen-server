package com.inspur.beichen.upgrade;

import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.web.SystemController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Server 自身升级接口：上传/应用/回退/历史/归档与归档删除。
 *
 * <p>权限点统一为 {@code system:upgrade}；应用与回退接入双人复核门禁，
 * 开启审批时返回 202 且不执行替换。</p>
 */
@RestController
public class UpgradeController {

    /** 归档删除请求体。 */
    public record VersionRequest(String version) {
    }

    /** 回退请求体：version 必填，operator 可选（默认 web）。 */
    public record RollbackRequest(String version, String operator) {
    }

    private final UpgradeManager upgrader;
    /** 审批门禁；为 null 时直接执行（用于未接入审批的装配或单测）。 */
    private final ApprovalGate approvalGate;

    /** 装配审批门禁，用于 apply/rollback-to 的双人复核拦截。 */
    public UpgradeController(UpgradeManager upgrader, ApprovalGate approvalGate) {
        this.upgrader = upgrader;
        this.approvalGate = approvalGate;
    }

    /** 不装配审批门禁的构造器，所有升级动作直接执行。 */
    public UpgradeController(UpgradeManager upgrader) {
        this(upgrader, null);
    }

    /** 升级管理器为空或配置禁用时视为未启用。 */
    private boolean disabled() {
        return upgrader == null || !upgrader.isEnabled();
    }

    /** 写操作在升级功能未启用时统一返回 503。 */
    private static ResponseEntity<?> notEnabled() {
        return ResponseEntity.status(503).body(Map.of("error", "升级功能未启用"));
    }

    /**
     * 上传升级包：multipart 字段 {@code file}，成功返回 200 升级任务。
     * 包缺失/格式或校验错误返回 400；升级未启用返回 503。
     */
    @PostMapping("/api/v1/system/upgrade/upload")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> upload(@RequestParam(value = "file", required = false) MultipartFile file) {
        if (disabled()) {
            return notEnabled();
        }
        if (file == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "未找到文件字段 'file'"));
        }
        try (InputStream in = file.getInputStream()) {
            UpgradeTask task = upgrader.upload(in);
            return ResponseEntity.ok(task);
        } catch (UpgradeException e) {
            return ResponseEntity.badRequest().body(Map.of("error", message(e)));
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "读取上传内容失败: " + message(e)));
        }
    }

    /** 查询当前待应用（或最近一次应用）的任务；未启用时返回 {@code {"current":null}}。 */
    @GetMapping("/api/v1/system/upgrade/current")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> current() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("current", disabled() ? null : upgrader.current());
        return ResponseEntity.ok(body);
    }

    /**
     * 应用当前待升级包：开启审批时先经门禁返回 202 待审批，批准后由 ApprovalExecutor 执行；
     * 执行失败返回 500 {@code {task,error}}。
     */
    @PostMapping("/api/v1/system/upgrade/apply")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> apply(@RequestParam(value = "operator", required = false) String operator,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal,
                                   HttpServletRequest request) {
        if (disabled()) {
            return notEnabled();
        }
        String op = operator == null || operator.isEmpty() ? "web" : operator;
        if (approvalGate != null) {
            // 审批单记录当前版本、归档版本列表与 apply 标记，供审批人核对与执行器区分升级/回退
            ApprovalRequest req = new ApprovalRequest();
            req.extra = new LinkedHashMap<>();
            req.extra.put("current", SystemController.VERSION);
            req.extra.put("archive", String.join(",", archiveVersions(upgrader.archive())));
            req.extra.put("apply", "true");
            req.title = "应用系统升级（当前 " + SystemController.VERSION + "）";
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_SYSTEM_UPGRADE, "", true, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            UpgradeTask task = upgrader.apply(op);
            return ResponseEntity.ok(task);
        } catch (UpgradeException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("task", e.task);
            body.put("error", message(e));
            return ResponseEntity.status(500).body(body);
        }
    }

    /** 升级历史（最新在前）；未启用时返回空数组。 */
    @GetMapping("/api/v1/system/upgrade/history")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> history() {
        return ResponseEntity.ok(Map.of("history", disabled() ? List.of() : upgrader.history()));
    }

    /** 可回退的归档版本列表；未启用时返回空数组。 */
    @GetMapping("/api/v1/system/upgrade/archive")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> archive() {
        return ResponseEntity.ok(Map.of("versions", disabled() ? List.of() : upgrader.archive()));
    }

    /** 删除指定版本的归档升级包，成功返回剩余归档列表；参数或业务校验失败返回 400。 */
    @PostMapping("/api/v1/system/upgrade/archive/delete")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> deleteArchive(@RequestBody(required = false) VersionRequest body) {
        if (disabled()) {
            return notEnabled();
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: EOF"));
        }
        if (body.version() == null || body.version().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少 version 参数"));
        }
        try {
            upgrader.deleteArchive(body.version());
            return ResponseEntity.ok(Map.of("versions", upgrader.archive()));
        } catch (UpgradeException e) {
            return ResponseEntity.badRequest().body(Map.of("error", message(e)));
        }
    }

    /**
     * 回退到指定归档版本：开启审批时返回 202 待审批，批准后由 ApprovalExecutor 执行；
     * 回退失败返回 400 {@code {task,error}}。
     */
    @PostMapping("/api/v1/system/upgrade/rollback-to")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> rollbackTo(@RequestBody(required = false) RollbackRequest body,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                        AuthPrincipal principal,
                                        HttpServletRequest request) {
        if (disabled()) {
            return notEnabled();
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: EOF"));
        }
        if (body.version() == null || body.version().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少 version 参数"));
        }
        String op = body.operator() == null || body.operator().isEmpty() ? "web" : body.operator();
        if (approvalGate != null) {
            // 审批单额外记录 version 与 rollback 标记，执行器据此走 rollbackTo 而不是 apply
            ApprovalRequest req = new ApprovalRequest();
            req.extra = new LinkedHashMap<>();
            req.extra.put("version", body.version());
            req.extra.put("rollback", "true");
            req.extra.put("current", SystemController.VERSION);
            req.title = "回退系统到 " + body.version();
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_SYSTEM_UPGRADE, "", true, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            UpgradeTask task = upgrader.rollbackTo(body.version(), op);
            return ResponseEntity.ok(task);
        } catch (UpgradeException e) {
            Map<String, Object> bodyMap = new LinkedHashMap<>();
            bodyMap.put("task", e.task);
            bodyMap.put("error", message(e));
            return ResponseEntity.badRequest().body(bodyMap);
        }
    }

    /** 提取归档版本号列表，供审批单展示。 */
    private static List<String> archiveVersions(List<UpgradeArchiveEntry> entries) {
        List<String> out = new ArrayList<>();
        if (entries != null) {
            for (UpgradeArchiveEntry e : entries) {
                out.add(e.version);
            }
        }
        return out;
    }

    /** 取异常消息；没有 message 时退回异常类型文本，避免 Map.of 空值。 */
    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** 请求体 JSON 无法解析时统一返回 400 与可诊断原因。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> invalidJson(HttpMessageNotReadableException e) {
        Throwable cause = e.getMostSpecificCause();
        String detail = cause == null || cause.getMessage() == null ? "请求体不合法" : cause.getMessage();
        return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: " + detail));
    }

    /** 超过全局单文件 500MB 上限时返回 400。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "解析上传失败（单文件上限 500 MB）：文件过大"));
    }

    /** multipart 请求格式异常时返回 400，并保留底层原因。 */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> badMultipart(MultipartException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "解析上传失败（单文件上限 500 MB）："
                + (e.getMessage() == null ? "请求格式不合法" : e.getMessage())));
    }
}
