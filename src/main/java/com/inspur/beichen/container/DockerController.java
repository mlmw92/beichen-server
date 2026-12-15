package com.inspur.beichen.container;

import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Docker 管理面：端点来自 Agent 上报，读写由 Server 直连 daemon。
 * 只读用 {@code docker:read}，写操作用 {@code docker:write}（仅超管），写操作接审批门禁与审计。
 */
@RestController
public class DockerController {

    /** Docker 容器/镜像标识白名单正则（禁止路径分隔符）。 */
    private static final Pattern DOCKER_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    /** 停止/重启默认超时（秒）。 */
    private static final int DEFAULT_STOP_TIMEOUT = 10;
    /** 停止/重启最大超时（秒）。 */
    private static final int MAX_STOP_TIMEOUT = 30;
    /** 日志默认行数。 */
    private static final int DEFAULT_TAIL = 200;
    /** 日志最大行数。 */
    private static final int MAX_TAIL = 500;
    /** 日志时间窗上限（秒）。 */
    private static final int MAX_SINCE = 86400;

    /**
     * 整数参数解析结果。
     *
     * @param value 解析值
     * @param error 错误信息（null 表示合法）
     */
    private record IntParam(int value, String error) {
        /** 是否解析成功。 */
        boolean ok() {
            return error == null;
        }
    }

    /**
     * 布尔参数解析结果。
     *
     * @param value 解析值
     * @param error 错误信息（null 表示合法）
     */
    private record BoolParam(boolean value, String error) {
        /** 是否解析成功。 */
        boolean ok() {
            return error == null;
        }
    }

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** Docker 服务。 */
    private final DockerService service;
    /** 审批门禁。 */
    private final ApprovalGate approvalGate;
    /** 审计存储。 */
    private final AuditStore audit;

    /** 构造器，注入节点注册表、Docker 服务、审批门禁与审计存储。 */
    @Autowired
    public DockerController(NodeRegistry nodes, DockerService service,
                            ApprovalGate approvalGate, AuditStore audit) {
        this.nodes = nodes;
        this.service = service;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    /** 创建 DockerController 实例，接收NodeRegistry、DockerService。 */
    public DockerController(NodeRegistry nodes, DockerService service) {
        this(nodes, service, null, null);
    }

    // ---- 只读 ----

    /** 列出当前用户数据范围内的 Docker 端点。 */
    @GetMapping("/api/v1/container/docker/endpoints")
    @RequirePermission("docker:read")
    public ResponseEntity<?> endpoints(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<DockerService.EndpointView> list = service.endpoints(principal);
        return ResponseEntity.ok(Map.of("endpoints", list));
    }

    /** 查询 Docker daemon 基本信息。 */
    @GetMapping("/api/v1/container/docker/info")
    @RequirePermission("docker:read")
    public ResponseEntity<?> info(@RequestParam(required = false) String node,
                                  @RequestParam(required = false) String name,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        return query(r.ep, () -> service.info(r.ep));
    }

    /** 列出容器（all 默认 true 含已停止）。 */
    @GetMapping("/api/v1/container/docker/containers")
    @RequirePermission("docker:read")
    public ResponseEntity<?> containers(@RequestParam(required = false) String node,
                                        @RequestParam(required = false) String name,
                                        @RequestParam(required = false) String all,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                        AuthPrincipal principal) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        BoolParam allParam = boolParam(all, "all", true);
        if (!allParam.ok()) {
            return badRequest(allParam.error());
        }
        return query(r.ep, () -> service.containers(r.ep, allParam.value()));
    }

    /** 查询容器详情（白名单投影，不含环境变量值）。 */
    @GetMapping("/api/v1/container/docker/containers/{id}")
    @RequirePermission("docker:read")
    public ResponseEntity<?> inspect(@PathVariable String id,
                                     @RequestParam(required = false) String node,
                                     @RequestParam(required = false) String name,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        return query(r.ep, () -> service.inspect(r.ep, id.trim()));
    }

    /** 拉取容器最近日志（支持 tail 行数与 since 秒级时间窗）。 */
    @GetMapping("/api/v1/container/docker/containers/{id}/logs")
    @RequirePermission("docker:read")
    public ResponseEntity<?> logs(@PathVariable String id,
                                  @RequestParam(required = false) String node,
                                  @RequestParam(required = false) String name,
                                  @RequestParam(required = false) String tail,
                                  @RequestParam(required = false) String since,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        IntParam tailParam = intParam(tail, "tail", DEFAULT_TAIL, 1, MAX_TAIL);
        if (!tailParam.ok()) {
            return badRequest(tailParam.error());
        }
        IntParam sinceParam = intParam(since, "since", 0, 0, MAX_SINCE);
        if (!sinceParam.ok()) {
            return badRequest(sinceParam.error());
        }
        return query(r.ep, () -> service.logs(r.ep, id.trim(), tailParam.value(), sinceParam.value()));
    }

    /** 列出镜像。 */
    @GetMapping("/api/v1/container/docker/images")
    @RequirePermission("docker:read")
    public ResponseEntity<?> images(@RequestParam(required = false) String node,
                                    @RequestParam(required = false) String name,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        return query(r.ep, () -> service.images(r.ep));
    }

    // ---- 写操作 ----

    /** 启动容器（不支持 timeout 参数）。 */
    @PostMapping("/api/v1/container/docker/containers/{id}/start")
    @RequirePermission("docker:write")
    public ResponseEntity<?> start(@PathVariable String id,
                                   @RequestParam(required = false) String node,
                                   @RequestParam(required = false) String name,
                                   @RequestParam(required = false) String timeout,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal,
                                   HttpServletRequest request) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        if (timeout != null && !timeout.isBlank()) {
            return badRequest("启动容器不支持 timeout 参数");
        }
        Map<String, String> params = new LinkedHashMap<>();
        return writeLifecycle(request, principal, r.ep, "start", "启动容器", id.trim(), params, 0, null);
    }

    /** 停止容器（timeout 默认 10 秒，最大 30 秒）。 */
    @PostMapping("/api/v1/container/docker/containers/{id}/stop")
    @RequirePermission("docker:write")
    public ResponseEntity<?> stop(@PathVariable String id,
                                  @RequestParam(required = false) String node,
                                  @RequestParam(required = false) String name,
                                  @RequestParam(required = false) String timeout,
                                  @RequestParam(required = false) String reason,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal,
                                  HttpServletRequest request) {
        return lifecycleWithTimeout(id, node, name, timeout, reason, principal, request, "stop", "停止容器");
    }

    /** 重启容器（timeout 默认 10 秒，最大 30 秒）。 */
    @PostMapping("/api/v1/container/docker/containers/{id}/restart")
    @RequirePermission("docker:write")
    public ResponseEntity<?> restart(@PathVariable String id,
                                     @RequestParam(required = false) String node,
                                     @RequestParam(required = false) String name,
                                     @RequestParam(required = false) String timeout,
                                     @RequestParam(required = false) String reason,
                                     @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                     AuthPrincipal principal,
                                     HttpServletRequest request) {
        return lifecycleWithTimeout(id, node, name, timeout, reason, principal, request, "restart", "重启容器");
    }

    /** 解析端点与 timeout 参数后执行带超时的生命周期写操作。 */
    private ResponseEntity<?> lifecycleWithTimeout(String id, String node, String name, String timeout,
                                                   String reason, AuthPrincipal principal,
                                                   HttpServletRequest request, String action, String label) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        IntParam timeoutParam = intParam(timeout, "timeout", DEFAULT_STOP_TIMEOUT, 0, MAX_STOP_TIMEOUT);
        if (!timeoutParam.ok()) {
            return badRequest(timeoutParam.error());
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("timeout", String.valueOf(timeoutParam.value()));
        return writeLifecycle(request, principal, r.ep, action, label, id.trim(), params,
                timeoutParam.value(), reason);
    }

    /** 走审批门禁后执行启动/停止/重启，并记录审计。 */
    private ResponseEntity<?> writeLifecycle(HttpServletRequest request, AuthPrincipal principal,
                                             DockerEndpoint ep, String action, String label, String id,
                                             Map<String, String> params, int timeout, String reason) {
        if (approvalGate != null) {
            Map<String, String> approvalParams = new LinkedHashMap<>();
            approvalParams.putAll(params);
            approvalParams.put("action", action);
            approvalParams.put("node", ep.node());
            approvalParams.put("endpoint", ep.name());
            approvalParams.put("id", id);
            ApprovalRequest req = new ApprovalRequest();
            req.node = ep.node();
            req.params = approvalParams;
            req.title = label + " " + id + " @" + ep.node() + "/" + ep.name();
            req.reason = reason == null ? "" : reason.trim();
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_DOCKER_WRITE, "", true, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            ContainerQueryResult res;
            switch (action) {
                case "start" -> res = service.start(ep, id);
                case "stop" -> res = service.stop(ep, id, timeout);
                default -> res = service.restart(ep, id, timeout);
            }
            recordWrite(request, principal, ep, action, label + " " + id, null);
            return ResponseEntity.ok(res.toMap());
        } catch (DockerService.DockerProxyException e) {
            recordWrite(request, principal, ep, action, label + " " + id, e);
            return daemonError(ep, e.getMessage());
        }
    }

    /** 删除容器（force 默认 false，未删卷；走审批门禁）。 */
    @DeleteMapping("/api/v1/container/docker/containers/{id}")
    @RequirePermission("docker:write")
    public ResponseEntity<?> remove(@PathVariable String id,
                                    @RequestParam(required = false) String node,
                                    @RequestParam(required = false) String name,
                                    @RequestParam(required = false) String force,
                                    @RequestParam(required = false) String reason,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                    AuthPrincipal principal,
                                    HttpServletRequest request) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        BoolParam forceParam = boolParam(force, "force", false);
        if (!forceParam.ok()) {
            return badRequest(forceParam.error());
        }
        String cleanId = id.trim();
        if (approvalGate != null) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("force", String.valueOf(forceParam.value()));
            params.put("action", "rm");
            params.put("node", r.ep.node());
            params.put("endpoint", r.ep.name());
            params.put("id", cleanId);
            ApprovalRequest req = new ApprovalRequest();
            req.node = r.ep.node();
            req.params = params;
            req.title = "删除容器 " + cleanId + " @" + r.ep.node() + "/" + r.ep.name();
            req.reason = reason == null ? "" : reason.trim();
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_DOCKER_WRITE, "", true, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            ContainerQueryResult res = service.removeContainer(r.ep, cleanId, forceParam.value());
            recordWrite(request, principal, r.ep, "rm", "删除容器 " + cleanId, null);
            return ResponseEntity.ok(res.toMap());
        } catch (DockerService.DockerProxyException e) {
            recordWrite(request, principal, r.ep, "rm", "删除容器 " + cleanId, e);
            return daemonError(r.ep, e.getMessage());
        }
    }

    /** 删除镜像（force 默认 false；走审批门禁）。 */
    @DeleteMapping("/api/v1/container/docker/images/{id}")
    @RequirePermission("docker:write")
    public ResponseEntity<?> removeImage(@PathVariable String id,
                                         @RequestParam(required = false) String node,
                                         @RequestParam(required = false) String name,
                                         @RequestParam(required = false) String force,
                                         @RequestParam(required = false) String reason,
                                         @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                         AuthPrincipal principal,
                                         HttpServletRequest request) {
        Resolved r = resolve(node, name, principal);
        if (r.error != null) {
            return r.error;
        }
        if (!DOCKER_ID.matcher(id == null ? "" : id.trim()).matches()) {
            return badRequest("容器 / 镜像标识不合法（只允许字母、数字与 . _ -，且不能含路径分隔符）");
        }
        BoolParam forceParam = boolParam(force, "force", false);
        if (!forceParam.ok()) {
            return badRequest(forceParam.error());
        }
        String cleanId = id.trim();
        if (approvalGate != null) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("force", String.valueOf(forceParam.value()));
            params.put("action", "image.rm");
            params.put("node", r.ep.node());
            params.put("endpoint", r.ep.name());
            params.put("id", cleanId);
            ApprovalRequest req = new ApprovalRequest();
            req.node = r.ep.node();
            req.params = params;
            req.title = "删除镜像 " + cleanId + " @" + r.ep.node() + "/" + r.ep.name();
            req.reason = reason == null ? "" : reason.trim();
            ResponseEntity<?> pending = approvalGate.check(request, principal,
                    ApprovalConfig.ENTRY_DOCKER_WRITE, "", true, req);
            if (pending != null) {
                return pending;
            }
        }
        try {
            ContainerQueryResult res = service.removeImage(r.ep, cleanId, forceParam.value());
            recordWrite(request, principal, r.ep, "image.rm", "删除镜像 " + cleanId, null);
            return ResponseEntity.ok(res.toMap());
        } catch (DockerService.DockerProxyException e) {
            recordWrite(request, principal, r.ep, "image.rm", "删除镜像 " + cleanId, e);
            return daemonError(r.ep, e.getMessage());
        }
    }

    // ---- 内部 ----

    /**
     * 端点解析结果。
     *
     * @param ep    解析到的端点
     * @param error 错误响应（非 null 表示解析失败）
     */
    private record Resolved(DockerEndpoint ep, ResponseEntity<?> error) {
    }

    /** 根据 node/name 定位 Docker 端点并校验主体数据范围。 */
    private Resolved resolve(String node, String name, AuthPrincipal principal) {
        if (node == null || node.isBlank() || name == null || name.isBlank()) {
            return new Resolved(null, badRequest("缺少 node / name 参数（Docker 端点由这两个值共同定位）"));
        }
        Optional<DockerEndpoint> found = service.resolve(node.trim(), name.trim());
        if (found.isEmpty() || !service.inScope(principal, found.get())) {
            return new Resolved(null, ResponseEntity.status(404).body(Map.of(
                    "error", "Docker 端点不存在，或不在你的数据范围内")));
        }
        return new Resolved(found.get(), null);
    }

    /** 只读查询函数式接口。 */
    private interface Query {
        /** 执行查询。 */
        ContainerQueryResult run();
    }

    /** 执行只读查询，daemon 异常转为 502。 */
    private ResponseEntity<?> query(DockerEndpoint ep, Query query) {
        try {
            return ResponseEntity.ok(query.run().toMap());
        } catch (DockerService.DockerProxyException e) {
            return daemonError(ep, e.getMessage());
        }
    }

    /** 构造 502 daemon 错误响应。 */
    private static ResponseEntity<?> daemonError(DockerEndpoint ep, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("node", ep.node());
        body.put("endpoint", ep.name());
        body.put("live", false);
        return ResponseEntity.status(502).body(body);
    }

    /** 构造 400 错误响应。 */
    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }

    /** 记录 Docker 写操作审计（失败不阻断返回）。 */
    private void recordWrite(HttpServletRequest request, AuthPrincipal principal, DockerEndpoint ep,
                             String action, String detail, DockerService.DockerProxyException err) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.user = principal == null || principal.username() == null ? "" : principal.username();
            e.method = request == null ? "" : request.getMethod();
            e.path = request == null ? "" : request.getRequestURI();
            e.status = err == null ? 200 : 502;
            e.remoteIP = ApprovalGate.clientIP(request);
            e.succeeded = err == null;
            e.category = "docker";
            e.action = action;
            e.detail = detail + "（节点 " + ep.node() + "，端点 " + ep.name() + "）";
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断写操作结果
        }
    }

    /** 解析并校验整数查询参数。 */
    private static IntParam intParam(String raw, String key, int def, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return new IntParam(def, null);
        }
        int v;
        try {
            v = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return new IntParam(0, key + " 必须是整数");
        }
        if (v < min || v > max) {
            return new IntParam(0, key + " 超出允许范围（" + min + " ~ " + max + "）");
        }
        return new IntParam(v, null);
    }

    /** 解析布尔查询参数（兼容 1/0、t/f、true/false）。 */
    private static BoolParam boolParam(String raw, String key, boolean def) {
        if (raw == null || raw.isBlank()) {
            return new BoolParam(def, null);
        }
        String v = raw.trim();
        switch (v) {
            case "1", "t", "T", "TRUE", "true", "True" -> {
                return new BoolParam(true, null);
            }
            case "0", "f", "F", "FALSE", "false", "False" -> {
                return new BoolParam(false, null);
            }
            default -> {
                return new BoolParam(false, key + " 参数只接受 true / false");
            }
        }
    }
}
