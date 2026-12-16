package com.inspur.beichen.selfmon;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * HTTP 请求统计过滤器：位于过滤器链最外层，统计全部请求（含被鉴权拒绝的 401/403）
 * 与错误状态数，供自监控状态接口展示。
 */
public class HttpMetricsFilter extends OncePerRequestFilter {

    /** 自监控收集器。 */
    private final SelfMonitor monitor;

    /** 注入自监控收集器。 */
    public HttpMetricsFilter(SelfMonitor monitor) {
        this.monitor = monitor;
    }

    /** 放行请求并在返回时按最终状态码计数；链抛出异常时也计入一次请求。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } finally {
            monitor.addHttpRequest(response.getStatus());
        }
    }
}
