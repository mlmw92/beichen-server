package com.inspur.beichen.ingest;

import com.inspur.beichen.config.ServerConfig;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Agent 共享密钥校验器：认证关闭时放行，开启时使用常量时间比较防止时序攻击。 */
@Component
public class AgentAuth {

    /** Agent 认证配置。 */
    private final ServerConfig.AgentAuth config;

    /** 注入 Agent 认证配置。 */
    public AgentAuth(ServerConfig.AgentAuth config) {
        this.config = config;
    }

    /** 判断请求携带的密钥是否有效；认证未启用时恒为 true。 */
    public boolean authorized(String secret) {
        if (!config.enabled()) {
            return true;
        }
        return MessageDigest.isEqual(
                config.secret().getBytes(StandardCharsets.UTF_8),
                (secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8));
    }
}
