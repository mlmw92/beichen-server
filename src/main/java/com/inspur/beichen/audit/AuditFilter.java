package com.inspur.beichen.audit;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;

/** 记录所有管理类写请求（POST/PUT/DELETE/PATCH），Agent 上行与登录除外。 */
public class AuditFilter extends OncePerRequestFilter {

    /** 审计存储。 */
    private final AuditStore audit;

    /** 注入审计存储。 */
    public AuditFilter(AuditStore audit) {
        this.audit = audit;
    }

    /** 先放行请求，再根据响应状态记录审计事件；审计异常被吞掉以免阻断业务。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(request, response);
        if (excluded(request)) {
            return;
        }
        try {
            AuditEvent e = new AuditEvent();
            e.time = Instant.now();
            Object p = request.getAttribute(AuthFilter.PRINCIPAL_ATTR);
            e.user = p instanceof AuthPrincipal ap ? ap.username() : "";
            e.method = request.getMethod();
            e.path = request.getRequestURI();
            e.status = response.getStatus();
            e.remoteIP = request.getRemoteAddr();
            e.succeeded = response.getStatus() < 400;
            e.category = category(request.getRequestURI());
            e.action = request.getMethod().toLowerCase() + " " + request.getRequestURI();
            e.detail = request.getQueryString() == null ? "" : request.getQueryString();
            audit.record(e);
        } catch (RuntimeException ignored) {
            // 审计失败不阻断业务
        }
    }

    /** 判断请求是否为写操作（POST/PUT/DELETE/PATCH）。 */
    private static boolean isMutating(HttpServletRequest request) {
        String method = request.getMethod();
        return method.equals("POST") || method.equals("PUT") || method.equals("DELETE") || method.equals("PATCH");
    }

    /** 判断是否跳过审计：Agent 上报、登录、健康检查、WebSocket 及非写请求不记录。 */
    private static boolean excluded(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.equals("/api/v1/report") || path.equals("/api/v1/logs")) return true;
        if (path.startsWith("/api/v1/login")) return true;
        if (path.startsWith("/healthz") || path.startsWith("/readyz")) return true;
        if (path.startsWith("/ws")) return true;
        return !isMutating(request);
    }

    /** 从 /api/v1/<category>/... 中提取接口分类。 */
    private static String category(String path) {
        String p = path.startsWith("/api/v1/") ? path.substring(8) : path;
        int slash = p.indexOf('/');
        return slash > 0 ? p.substring(0, slash) : p;
    }
}
