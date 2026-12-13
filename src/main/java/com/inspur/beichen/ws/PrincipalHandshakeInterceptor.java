package com.inspur.beichen.ws;

import com.inspur.beichen.auth.AuthFilter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/** 把登录过滤器解析出的身份带进 WebSocket 会话，供节点范围校验使用。 */
public class PrincipalHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR = "beichen.principal";

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servlet) {
            Object p = servlet.getServletRequest().getAttribute(AuthFilter.PRINCIPAL_ATTR);
            if (p != null) {
                attributes.put(ATTR, p);
            }
        }
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
