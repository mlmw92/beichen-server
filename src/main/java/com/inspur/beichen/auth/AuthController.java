package com.inspur.beichen.auth;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 登录、登出与当前用户信息接口。 */
@RestController
public class AuthController {

    /** 认证服务。 */
    private final AuthService auth;
    /** 审计存储（可选注入，用于记录登录结果）。 */
    private AuditStore audit;
    /** 多用户存储（可选注入，用于读取资产范围标签键）。 */
    private AuthStore users;

    /** 注入认证服务。 */
    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** 可选注入审计存储。 */
    @Autowired(required = false)
    public void setAudit(AuditStore audit) {
        this.audit = audit;
    }

    /** 可选注入用户存储。 */
    @Autowired(required = false)
    public void setUsers(AuthStore users) {
        this.users = users;
    }

    /**
     * 登录：认证未启用时直接返回空 token；成功则签发 24 小时有效令牌，
     * 同时写入 HttpOnly Cookie 并记录登录审计。
     */
    @PostMapping("/api/v1/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody LoginRequest req,
                                                     jakarta.servlet.http.HttpServletRequest request) {
        if (!auth.enabled()) {
            return ResponseEntity.ok(Map.of("token", "", "authEnabled", false));
        }
        Optional<AuthPrincipal> principal = auth.login(req.username(), req.password());
        if (principal.isEmpty()) {
            record(request, req.username(), false, 401, "用户名或密码错误");
            return ResponseEntity.status(401).body(Map.of("error", "用户名或密码错误"));
        }
        auth.touchLogin(principal.get().username(), request.getRemoteAddr());
        record(request, principal.get().username(), true, 200, "登录成功");
        String token = auth.issueToken(principal.get());
        ResponseCookie cookie = ResponseCookie.from("yingzhao_token", token)
                .httpOnly(true).path("/").maxAge(Duration.ofHours(24)).build();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("username", principal.get().username());
        body.put("authEnabled", true);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(body);
    }

    /** 登出：通过过期 Cookie 清除浏览器端令牌（无状态令牌无需服务端存储）。 */
    @PostMapping("/api/v1/logout")
    public ResponseEntity<Map<String, String>> logout() {
        ResponseCookie cookie = ResponseCookie.from("yingzhao_token", "").path("/").maxAge(0).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(Map.of("ok", "true"));
    }

    /** 返回当前登录用户的基本信息、权限与数据范围；未登录返回 401。 */
    @GetMapping("/api/v1/auth/me")
    public ResponseEntity<Map<String, Object>> me(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        if (p == null) {
            return ResponseEntity.status(401).body(Map.of("error", "未登录或会话已失效"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", p.username());
        body.put("displayName", p.displayName());
        body.put("roles", p.roles());
        body.put("permissions", p.permissions());
        body.put("scope", p.scope());
        body.put("tokenVersion", p.tokenVersion());
        body.put("assetScopeLabelKey", users == null ? "" : users.scopeLabelKey());
        return ResponseEntity.ok(body);
    }

    /** 修改当前用户的显示名（长度上限 64 字符）。 */
    @PutMapping("/api/v1/auth/me")
    public ResponseEntity<?> updateMe(@RequestBody UpdateMeRequest req,
                                      @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        if (p == null) {
            return ResponseEntity.status(401).body(Map.of("error", "未登录或会话已失效"));
        }
        if (users == null) {
            return ResponseEntity.status(503).body(Map.of("error", "未启用多用户存储"));
        }
        if (req.displayName() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "未提供任何可修改字段"));
        }
        if (req.displayName().length() > 64) {
            return ResponseEntity.badRequest().body(Map.of("error", "昵称过长（上限 64 字符）"));
        }
        users.updateDisplayName(p.username(), req.displayName().trim(), p.username());
        return ResponseEntity.ok(Map.of("ok", "true", "displayName", req.displayName().trim()));
    }

    /** 修改个人资料请求体。 */
    public record UpdateMeRequest(String displayName) {
    }

    /** 登录请求体（用户名 + 密码）。 */
    public record LoginRequest(String username, String password) {
    }

    /** 记录登录成功/失败审计事件；审计失败不阻断登录流程。 */
    private void record(jakarta.servlet.http.HttpServletRequest request, String username,
                        boolean succeeded, int status, String detail) {
        if (audit == null) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.time = Instant.now();
            e.user = username == null ? "" : username;
            e.method = request.getMethod();
            e.path = request.getRequestURI();
            e.status = status;
            e.remoteIP = request.getRemoteAddr();
            e.succeeded = succeeded;
            e.category = "auth";
            e.action = "login";
            e.detail = detail;
            audit.record(e);
        } catch (RuntimeException ignored) {
        }
    }
}
