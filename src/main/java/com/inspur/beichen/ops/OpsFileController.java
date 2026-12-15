package com.inspur.beichen.ops;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件分发（file.push）的上传侧接口。
 *
 * <p>上传与下发刻意分成两步：先 POST /ops/files 拿到引用号（fileId），再用它创建 file.push 任务。
 * 上传与下发同级（ops:exec）：只读用户能上传就等于能把任意内容塞进平台；列举是只读的（ops:read）。</p>
 */
@RestController
public class OpsFileController {

    /** 运维服务（文件存储访问）。 */
    private final OpsService ops;
    /** 审计存储。 */
    private final AuditStore audit;

    /** 创建 OpsFileController 实例，接收OpsService、AuditStore。 */
    @Autowired
    public OpsFileController(OpsService ops, AuditStore audit) {
        this.ops = ops;
        this.audit = audit;
    }

    /** 无审计依赖的简化构造器（测试用）。 */
    public OpsFileController(OpsService ops) {
        this(ops, null);
    }

    /** 上传一个待分发的文件（multipart，表单字段 file）。 */
    @PostMapping("/api/v1/ops/files")
    @RequirePermission("ops:exec")
    public ResponseEntity<?> upload(@RequestParam(value = "file", required = false) MultipartFile file,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        if (ops == null || !ops.filesEnabled()) {
            return ResponseEntity.status(503).body(Map.of("error", "下行操作通道未启用"));
        }
        if (file == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少上传文件（表单字段 file）"));
        }
        String operator = principal == null || principal.username() == null ? "" : principal.username();
        OpsFileRecord rec;
        try {
            rec = ops.saveFile(file.getOriginalFilename(), file.getBytes(), operator);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    e.getMessage() == null ? "上传内容不合法" : e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(500).body(Map.of("error",
                    e.getMessage() == null ? "保存上传文件失败" : e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "读取上传内容失败：" + e.getMessage()));
        }
        recordUploadAudit(request, principal, rec);
        return ResponseEntity.status(201).body(rec);
    }

    /** 列出已上传的文件（新上传的在前），供界面复用。 */
    @GetMapping("/api/v1/ops/files")
    @RequirePermission("ops:read")
    public ResponseEntity<?> list(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        List<OpsFileRecord> files = ops == null ? null : ops.listFiles();
        if (files == null) {
            // 刻意给空数组而不是 null：前端列表不该为“没有数据”多写一个分支。
            files = List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("files", files);
        return ResponseEntity.ok(body);
    }

    /** multipart 超过 Spring 全局上限（当前 500MB）时返回 400；256KiB 业务上限由 OpsFileStore 校验。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.badRequest().body(Map.of("error",
                "解析上传内容失败：文件超过服务端上传大小上限"));
    }

    /** multipart 请求格式异常时返回 400，并保留底层原因。 */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> badMultipart(MultipartException e) {
        return ResponseEntity.badRequest().body(Map.of("error",
                "解析上传内容失败："
                        + (e.getMessage() == null ? "请求格式不合法" : e.getMessage())));
    }

    /** 记录文件上传审计事件（失败不阻断上传）。 */
    private void recordUploadAudit(HttpServletRequest request, AuthPrincipal principal, OpsFileRecord rec) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = principal == null || principal.username() == null ? "" : principal.username();
            e.method = request == null ? "POST" : request.getMethod();
            e.path = request == null ? "/api/v1/ops/files" : request.getRequestURI();
            e.status = 201;
            e.remoteIP = clientIP(request);
            e.succeeded = true;
            e.category = "management";
            e.action = "ops.file.upload";
            e.detail = "上传待分发文件 " + rec.ref() + "（" + rec.name() + "，" + rec.size()
                    + " 字节，sha256=" + rec.sha256() + "）";
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断上传
        }
    }

    /** 提取客户端 IP（去除 IPv6 方括号/端口形态中的端口部分）。 */
    private static String clientIP(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String addr = request.getRemoteAddr();
        if (addr == null) {
            return "";
        }
        addr = addr.strip();
        int colon = addr.lastIndexOf(':');
        if (colon > 0 && addr.indexOf(':') == colon && colon < addr.length() - 1) {
            return addr.substring(0, colon);
        }
        return addr;
    }
}
