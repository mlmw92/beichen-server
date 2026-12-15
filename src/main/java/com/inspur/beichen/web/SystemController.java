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

/** 系统级接口：版本、就绪检查、公开状态页、界面设置、Agent 安装信息与密钥校验。 */
@RestController
public class SystemController {

    /** 当前服务版本号。 */
    public static final String VERSION = "0.1.0-SNAPSHOT";

    /** 配置文档存储（用于 ui_settings）。 */
    private final ConfigDocumentStore documents;
    /** 密钥材料，提供配置文档加解密主密钥。 */
    private final KeyMaterial keys;
    /** Agent 认证配置（安装命令拼接与密钥下发）。 */
    private final LegacyConfig.AgentAuth agentAuth;
    /** 运行期 Agent 密钥校验器。 */
    private final AgentAuth agentAuthCheck;
    /** 拨测公开状态服务。 */
    private final DialStatusService dialStatus;

    /** 注入配置文档、密钥、Agent 认证与拨测状态依赖。 */
    public SystemController(ConfigDocumentStore documents, KeyMaterial keys,
                            LegacyConfig.AgentAuth agentAuth, AgentAuth agentAuthCheck,
                            DialStatusService dialStatus) {
        this.documents = documents;
        this.keys = keys;
        this.agentAuth = agentAuth;
        this.agentAuthCheck = agentAuthCheck;
        this.dialStatus = dialStatus;
    }

    /** 返回服务名称、版本与构建时间（当前构建时间留空）。 */
    @GetMapping("/api/v1/version")
    public Map<String, Object> version() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("server", VERSION);
        body.put("buildTime", "");
        body.put("version", VERSION);
        body.put("name", "beichen-server");
        return body;
    }

    /** 就绪检查：当前实现始终返回 ok。 */
    @GetMapping("/readyz")
    public Map<String, Object> readyz() {
        return Map.of("status", "ok");
    }

    /** 对外状态页（免登录）：数据来自公开且启用的拨测任务，不暴露内部目标与错误。 */
    @GetMapping("/api/v1/status")
    public Map<String, Object> publicStatus() {
        return dialStatus.status();
    }

    /** 读取界面设置 JSON；配置不存在或解析失败时返回默认界面文案。 */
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

    /** 保存界面设置 JSON（需 system:config 权限）；持久化失败抛出 409 由统一异常处理。 */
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

    /**
     * 生成 Agent/Edge/Hub 安装命令与模板（需 agent:secret:read 权限）。
     * serverURL 优先取 X-Forwarded-Proto/Host，再回退到 Host 与本地监听端口；
     * 启用 Agent 认证时把 --secret 拼进命令并单独返回。
     */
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

    /** Agent 校验自身密钥是否有效：错误返回 401，正确返回 ok。 */
    @GetMapping("/api/v1/agent/check")
    public org.springframework.http.ResponseEntity<?> agentCheck(
            @RequestHeader(value = "X-Agent-Secret", required = false) String secret) {
        if (!agentAuthCheck.authorized(secret)) {
            return org.springframework.http.ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        return org.springframework.http.ResponseEntity.ok(Map.of("status", "ok"));
    }
}
