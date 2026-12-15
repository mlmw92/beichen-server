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

    /** 回退请求体。 */
    public record RollbackRequest(String version, String operator) {
    }

    private final UpgradeManager upgrader;
    private final ApprovalGate approvalGate;

    public UpgradeController(UpgradeManager upgrader, ApprovalGate approvalGate) {
        this.upgrader = upgrader;
        this.approvalGate = approvalGate;
    }

    public UpgradeController(UpgradeManager upgrader) {
        this(upgrader, null);
    }

    private boolean disabled() {
        return upgrader == null || !upgrader.isEnabled();
    }

    private static ResponseEntity<?> notEnabled() {
        return ResponseEntity.status(503).body(Map.of("error", "升级功能未启用"));
    }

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

    @GetMapping("/api/v1/system/upgrade/current")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> current() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("current", disabled() ? null : upgrader.current());
        return ResponseEntity.ok(body);
    }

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

    @GetMapping("/api/v1/system/upgrade/history")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> history() {
        return ResponseEntity.ok(Map.of("history", disabled() ? List.of() : upgrader.history()));
    }

    @GetMapping("/api/v1/system/upgrade/archive")
    @RequirePermission("system:upgrade")
    public ResponseEntity<?> archive() {
        return ResponseEntity.ok(Map.of("versions", disabled() ? List.of() : upgrader.archive()));
    }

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

    private static List<String> archiveVersions(List<UpgradeArchiveEntry> entries) {
        List<String> out = new ArrayList<>();
        if (entries != null) {
            for (UpgradeArchiveEntry e : entries) {
                out.add(e.version);
            }
        }
        return out;
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> invalidJson(HttpMessageNotReadableException e) {
        Throwable cause = e.getMostSpecificCause();
        String detail = cause == null || cause.getMessage() == null ? "请求体不合法" : cause.getMessage();
        return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: " + detail));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "解析上传失败（单文件上限 500 MB）：文件过大"));
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> badMultipart(MultipartException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "解析上传失败（单文件上限 500 MB）："
                + (e.getMessage() == null ? "请求格式不合法" : e.getMessage())));
    }
}
