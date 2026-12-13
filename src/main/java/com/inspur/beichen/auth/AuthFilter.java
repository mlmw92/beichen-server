package com.inspur.beichen.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;

public class AuthFilter extends OncePerRequestFilter {

    public static final String PRINCIPAL_ATTR = "beichen.principal";

    private final AuthService auth;

    public AuthFilter(AuthService auth) {
        this.auth = auth;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!auth.enabled() || isPublic(request)) {
            if (!auth.enabled()) {
                request.setAttribute(PRINCIPAL_ATTR, AuthPrincipal.superAdmin("anonymous"));
            }
            chain.doFilter(request, response);
            return;
        }
        String token = bearer(request);
        if (token == null) {
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie c : cookies) {
                    if ("yingzhao_token".equals(c.getName())) {
                        token = c.getValue();
                        break;
                    }
                }
            }
        }
        Optional<AuthPrincipal> principal = auth.verify(token);
        if (principal.isEmpty()) {
            response.setStatus(401);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"未登录或登录已过期\"}");
            return;
        }
        request.setAttribute(PRINCIPAL_ATTR, principal.get());
        chain.doFilter(request, response);
    }

    private static String bearer(HttpServletRequest request) {
        String h = request.getHeader("Authorization");
        if (h == null || !h.startsWith("Bearer ")) {
            return null;
        }
        String token = h.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean isPublic(HttpServletRequest request) {
        String path = request.getRequestURI();
        String method = request.getMethod();
        if (path.equals("/") || path.startsWith("/assets/")) return true;
        if (path.startsWith("/api/v1/login")) return true;
        if (path.equals("/api/v1/auth-info")) return true;
        if (path.equals("/api/v1/version")) return true;
        if (method.equals("POST") && (path.equals("/api/v1/report") || path.equals("/api/v1/logs"))) return true;
        if (method.equals("GET") && path.equals("/api/v1/status")) return true;
        if (method.equals("GET") && path.startsWith("/api/v1/ui/settings")) return true;
        if (path.startsWith("/api/v1/agent/check")) return true;
        if (path.startsWith("/install/") || path.startsWith("/bin/")) return true;
        // 静态前端与 SPA 路由：任何非 /api、非 /ws 的 GET 都放行，
        // 由页面自身在拿到 401 后跳登录（与 Go 版的同源托管一致）。
        if (method.equals("GET") && !path.startsWith("/api/") && !path.startsWith("/ws")) return true;
        return path.equals("/healthz") || path.equals("/readyz");
    }
}
