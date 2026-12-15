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

    /** 会话属性键：保存当前连接的身份主体。 */
    public static final String ATTR = "beichen.principal";

    /** 握手前从 Servlet 请求属性复制身份到 WebSocket 会话属性；始终放行握手。 */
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

    /** 握手后无需处理。 */
    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
