package com.inspur.beichen.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** 上报体上限：与 Go 版一致，日志上限的 4 倍；超限直接 413。 */
public class BodyLimitFilter extends OncePerRequestFilter {

    /** 单请求允许的最大 Content-Length 字节数。 */
    private final long maxBytes;

    /** 指定请求体上限。 */
    public BodyLimitFilter(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    /**
     * 根据 Content-Length 预判请求体是否超限，超限直接返回 413 JSON；
     * 未携带 Content-Length（如分块传输）时交给后续处理。
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long len = request.getContentLengthLong();
        if (len > maxBytes) {
            response.setStatus(413);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"payload too large\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
