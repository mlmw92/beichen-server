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

@RestController
public class AuthController {

    private final AuthService auth;
    private AuditStore audit;
    private AuthStore users;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @Autowired(required = false)
    public void setAudit(AuditStore audit) {
        this.audit = audit;
    }

    @Autowired(required = false)
    public void setUsers(AuthStore users) {
        this.users = users;
    }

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

    @PostMapping("/api/v1/logout")
    public ResponseEntity<Map<String, String>> logout() {
        ResponseCookie cookie = ResponseCookie.from("yingzhao_token", "").path("/").maxAge(0).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(Map.of("ok", "true"));
    }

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

    public record UpdateMeRequest(String displayName) {
    }

    public record LoginRequest(String username, String password) {
    }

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
