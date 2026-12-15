package com.inspur.beichen.ws;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** 注册 WebSocket 端点：/ws 交给 MetricsWsHandler，并通过握手拦截器传递登录身份。 */
@Configuration
@EnableWebSocket
public class WsConfig implements WebSocketConfigurer {

    /** 实时指标 WebSocket 处理器。 */
    private final MetricsWsHandler handler;

    /** 注入 WebSocket 处理器。 */
    public WsConfig(MetricsWsHandler handler) {
        this.handler = handler;
    }

    /**
     * 注册 /ws 端点：Origin 交由 MetricsWsHandler 在建立连接时做同源校验，
     * 因此这里允许所有 OriginPattern（非浏览器客户端可能不带 Origin）。
     */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws")
                .addInterceptors(new PrincipalHandshakeInterceptor())
                .setAllowedOriginPatterns("*");
    }
}
