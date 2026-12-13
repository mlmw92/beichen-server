package com.inspur.beichen.ingest;

import com.inspur.beichen.config.LegacyConfig;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class AgentAuth {

    private final LegacyConfig.AgentAuth config;

    public AgentAuth(LegacyConfig.AgentAuth config) {
        this.config = config;
    }

    public boolean authorized(String secret) {
        if (!config.enabled()) {
            return true;
        }
        return MessageDigest.isEqual(
                config.secret().getBytes(StandardCharsets.UTF_8),
                (secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8));
    }
}
