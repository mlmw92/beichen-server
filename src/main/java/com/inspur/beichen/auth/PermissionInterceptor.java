package com.inspur.beichen.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

@Component
public class PermissionInterceptor implements HandlerInterceptor {

    private final AuthService auth;

    public PermissionInterceptor(ObjectProvider<AuthService> authProvider) {
        this.auth = authProvider.getIfAvailable();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequirePermission need = method.getMethodAnnotation(RequirePermission.class);
        if (need == null) {
            need = method.getBeanType().getAnnotation(RequirePermission.class);
        }
        if (need == null) {
            return true;
        }
        if (auth == null || !auth.enabled()) {
            return true;
        }
        Object attr = request.getAttribute(AuthFilter.PRINCIPAL_ATTR);
        if (!(attr instanceof AuthPrincipal principal)) {
            write(response, 401, "{\"error\":\"未登录或会话已失效\"}");
            return false;
        }
        if (!principal.hasPermission(need.value())) {
            write(response, 403, "{\"error\":\"无权限执行该操作\",\"permission\":\"" + need.value() + "\"}");
            return false;
        }
        return true;
    }

    private static void write(HttpServletResponse response, int status, String body) throws Exception {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(body);
    }
}
