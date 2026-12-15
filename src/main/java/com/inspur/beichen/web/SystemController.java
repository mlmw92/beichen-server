package com.inspur.beichen.web;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.configdoc.KeyMaterial;
import com.inspur.beichen.dial.DialStatusService;
import com.inspur.beichen.ingest.AgentAuth;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class SystemController {

    private static final String VERSION = "0.1.0-SNAPSHOT";

    private final ConfigDocumentStore documents;
    private final KeyMaterial keys;
    private final LegacyConfig.AgentAuth agentAuth;
    private final AgentAuth agentAuthCheck;
    private final DialStatusService dialStatus;

    public SystemController(ConfigDocumentStore documents, KeyMaterial keys,
                            LegacyConfig.AgentAuth agentAuth, AgentAuth agentAuthCheck,
                            DialStatusService dialStatus) {
        this.documents = documents;
        this.keys = keys;
        this.agentAuth = agentAuth;
        this.agentAuthCheck = agentAuthCheck;
        this.dialStatus = dialStatus;
    }

    @GetMapping("/api/v1/version")
    public Map<String, Object> version() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("server", VERSION);
        body.put("buildTime", "");
        body.put("version", VERSION);
        body.put("name", "beichen-server");
        return body;
    }

    @GetMapping("/readyz")
    public Map<String, Object> readyz() {
        return Map.of("status", "ok");
    }

    /** 对外状态页（免登录）：数据来自公开且启用的拨测任务，不暴露内部目标与错误。 */
    @GetMapping("/api/v1/status")
    public Map<String, Object> publicStatus() {
        return dialStatus.status();
    }

    @GetMapping("/api/v1/ui/settings")
    public Map<String, Object> settings() {
        ConfigDocumentPersister p = new ConfigDocumentPersister(documents, "ui_settings", keys.masterKey(), "json");
        byte[] data = p.load();
        if (data == null) {
            Map<String, Object> defaults = new LinkedHashMap<>();
            defaults.put("name", "北辰");
            defaults.put("logo", "");
            defaults.put("footer", "");
            defaults.put("subtitle", "运维平台");
            return defaults;
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(data, Map.class);
        } catch (Exception e) {
            return Map.of("name", "北辰", "logo", "", "footer", "", "subtitle", "运维平台");
        }
    }

    @PutMapping("/api/v1/ui/settings")
    @RequirePermission("system:config")
    public Map<String, Object> saveSettings(@RequestBody Map<String, Object> body) {
        try {
            byte[] data = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(body);
            new ConfigDocumentPersister(documents, "ui_settings", keys.masterKey(), "json")
                    .save(data, "system");
            return Map.of("ok", true, "config", body);
        } catch (Exception e) {
            throw new IllegalStateException("保存界面设置失败", e);
        }
    }

    @GetMapping("/api/v1/install-info")
    @RequirePermission("agent:secret:read")
    public Map<String, Object> installInfo(jakarta.servlet.http.HttpServletRequest request) {
        String scheme = request.getHeader("X-Forwarded-Proto");
        if (scheme == null || scheme.isBlank()) {
            scheme = request.getScheme();
        }
        String host = request.getHeader("X-Forwarded-Host");
        if (host == null || host.isBlank()) {
            host = request.getHeader("Host");
        }
        if (host == null || host.isBlank()) {
            host = "127.0.0.1:" + request.getServerPort();
        }
        String srv = scheme + "://" + host;
        String secretPart = agentAuth.enabled() && agentAuth.secret() != null && !agentAuth.secret().isBlank()
                ? " --secret " + agentAuth.secret() : "";
        String command = "curl -fsSL " + srv + "/install/agent-install.sh | bash -s -- --server " + srv +
                " --base-url " + srv + "/bin --yes" + secretPart;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverURL", srv);
        body.put("command", command);
        body.put("authEnabled", agentAuth.enabled());
        body.put("secret", secretPart);
        body.put("proxyTemplates", Map.of(
                "edge", Map.of("command", "curl -fsSL " + srv + "/install/agent-install.sh | bash -s -- --mode edge" +
                        " --listen :18080 --hub-addr <HUB_IP>:8443 --server " + srv + " --base-url " + srv + "/bin" + secretPart),
                "agent", Map.of("command", command),
                "hub", Map.of("command", "curl -fsSL " + srv + "/install/agent-install.sh | bash -s -- --mode hub" +
                        " --listen :8443 --server " + srv + secretPart)));
        return body;
    }

    @GetMapping("/api/v1/agent/check")
    public org.springframework.http.ResponseEntity<?> agentCheck(
            @RequestHeader(value = "X-Agent-Secret", required = false) String secret) {
        if (!agentAuthCheck.authorized(secret)) {
            return org.springframework.http.ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        return org.springframework.http.ResponseEntity.ok(Map.of("status", "ok"));
    }
}
