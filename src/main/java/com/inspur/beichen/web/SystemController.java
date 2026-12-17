package com.inspur.beichen.web;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.dial.DialStatusService;
import com.inspur.beichen.ingest.AgentAuth;
import com.inspur.beichen.node.AgentUpgradeService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** 系统级接口：版本、就绪检查、公开状态页、Agent 安装信息与密钥校验（界面设置在 UiSettingsController）。 */
@RestController
public class SystemController {

    /** 当前服务版本号。 */
    public static final String VERSION = "0.1.0-SNAPSHOT";

    /** Agent 认证配置（安装命令拼接与密钥下发）。 */
    private final LegacyConfig.AgentAuth agentAuth;
    /** 运行期 Agent 密钥校验器。 */
    private final AgentAuth agentAuthCheck;
    /** 拨测公开状态服务。 */
    private final DialStatusService dialStatus;
    /** 就绪探针检查服务。 */
    private final ReadinessService readiness;
    /** Agent 升级服务，用于读取 CDN 中的最新 Agent 版本。 */
    private final AgentUpgradeService agentUpgrade;
    /** 管理端登录认证配置（用于安装信息的密钥保护判断）。 */
    private LegacyConfig.Auth authConfig;

    /** 注入 Agent 认证、拨测状态、就绪检查与 Agent 升级服务依赖。 */
    public SystemController(LegacyConfig.AgentAuth agentAuth, AgentAuth agentAuthCheck,
                            DialStatusService dialStatus, ReadinessService readiness,
                            AgentUpgradeService agentUpgrade) {
        this.agentAuth = agentAuth;
        this.agentAuthCheck = agentAuthCheck;
        this.dialStatus = dialStatus;
        this.readiness = readiness;
        this.agentUpgrade = agentUpgrade;
    }

    /** 可选注入管理端登录认证配置（安装信息在未开启登录认证时拒绝下发 Agent 密钥）。 */
    @Autowired(required = false)
    public void setAuthConfig(LegacyConfig.Auth authConfig) {
        this.authConfig = authConfig;
    }

    /** 返回服务名称、版本、构建时间与 CDN 中最新 Agent 版本（当前构建时间留空）。 */
    @GetMapping("/api/v1/version")
    public Map<String, Object> version() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("server", VERSION);
        body.put("buildTime", "");
        body.put("version", VERSION);
        body.put("name", "beichen-server");
        body.put("agent", agentUpgrade == null ? "" : agentUpgrade.latestVersion());
        return body;
    }

    /**
     * 就绪检查（公开）：校验时序库、状态库与告警评估循环，任一失败返回 503 degraded。
     */
    @GetMapping("/readyz")
    public org.springframework.http.ResponseEntity<Map<String, Object>> readyz() {
        ReadinessService.Result result = readiness.check();
        return org.springframework.http.ResponseEntity
                .status(result.ready() ? 200 : 503)
                .body(result.body());
    }

    /** 对外状态页（免登录）：数据来自公开且启用的拨测任务，不暴露内部目标与错误。 */
    @GetMapping("/api/v1/status")
    public Map<String, Object> publicStatus() {
        return dialStatus.status();
    }

    /**
     * 生成 Agent/Edge/Hub 安装命令与完整代理模板（需 agent:secret:read 权限）。
     * serverURL 优先取 X-Forwarded-Proto/Host，再回退到 Host 与本地监听端口；
     * 启用 Agent 认证时把 --secret 拼进命令并单独返回；若 Agent 认证开启但登录认证未开启，
     * 无法确认请求者为管理员，返回 403 避免匿名获取 Agent 密钥。
     */
    @GetMapping("/api/v1/install-info")
    @RequirePermission("agent:secret:read")
    public ResponseEntity<?> installInfo(jakarta.servlet.http.HttpServletRequest request) {
        // 与 Go 版一致：Agent 密钥是长期凭据，登录认证关闭时拒绝下发含密钥的安装命令
        if (agentAuth.enabled() && (authConfig == null || !authConfig.enabled())) {
            return ResponseEntity.status(403).body(Map.of("error",
                    "Agent 接入认证已开启，请先开启 Server 登录认证后获取安装信息"));
        }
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
        String command = "curl -fsSL " + srv + "/install/agent-install.sh | bash -s -- --server " + srv + secretPart;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverURL", srv);
        body.put("command", command);
        body.put("authEnabled", agentAuth.enabled());
        // 已格式化为 " --secret xxx" 便于前端直接拼接代理命令
        body.put("secret", secretPart);
        body.put("proxyTemplates", proxyTemplates(srv, secretPart));
        return ResponseEntity.ok(body);
    }

    /** 构造网闸代理场景的 edge/agent/hub 命令与 YAML 配置模板（占位符由部署人员替换）。 */
    private static Map<String, Object> proxyTemplates(String srv, String secretPart) {
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("command", "curl -fsSL http://<EDGE_DOWNLOAD_HOST>:8080/install/agent-install.sh | bash -s --" +
                " --mode edge --listen :18080 --hub-addr <HUB_IP>:8443 --server http://<EDGE_REPORT_HOST>:8080" +
                " --base-url http://<EDGE_DOWNLOAD_HOST>:8080/bin --tls-cert /path/edge.crt --tls-key /path/edge.key" +
                " --tls-ca /path/ca.crt" + secretPart);
        edge.put("config", "mode: \"edge\"\n" +
                "serverURL: \"http://<EDGE_REPORT_HOST>:8080\"\n" +
                "proxy:\n" +
                "  listen: \":18080\"\n" +
                "  hubAddr: \"<HUB_IP>:8443\"\n" +
                "  tlsCert: \"/path/edge.crt\"\n" +
                "  tlsKey: \"/path/edge.key\"\n" +
                "  tlsCa: \"/path/ca.crt\"\n" +
                "  bufferSize: 1000\n" +
                "  poolSize: 2\n");
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("command", "curl -fsSL http://<EDGE_IP>:18080/install/agent-install.sh | bash -s --" +
                " --server http://<EDGE_IP>:18080 --base-url http://<EDGE_IP>:18080/bin --yes" + secretPart);
        Map<String, Object> hub = new LinkedHashMap<>();
        hub.put("command", "curl -fsSL " + srv + "/install/agent-install.sh | bash -s -- --mode hub" +
                " --listen :8443 --server " + srv + " --tls-cert /path/hub.crt --tls-key /path/hub.key" +
                " --tls-ca /path/ca.crt" + secretPart);
        hub.put("config", "mode: \"hub\"\n" +
                "serverURL: \"" + srv + "\"\n" +
                "proxy:\n" +
                "  listen: \":8443\"\n" +
                "  tlsCert: \"/path/hub.crt\"\n" +
                "  tlsKey: \"/path/hub.key\"\n" +
                "  tlsCa: \"/path/ca.crt\"\n");
        Map<String, Object> templates = new LinkedHashMap<>();
        templates.put("edge", edge);
        templates.put("agent", agent);
        templates.put("hub", hub);
        return templates;
    }

    /** Agent 校验自身密钥是否有效：认证关闭返回 ok+authEnabled=false；开启时密钥不匹配 401。 */
    @GetMapping("/api/v1/agent/check")
    public ResponseEntity<?> agentCheck(
            @RequestHeader(value = "X-Agent-Secret", required = false) String secret) {
        if (!agentAuth.enabled()) {
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("ok", true);
            ok.put("authEnabled", false);
            return ResponseEntity.ok(ok);
        }
        if (!agentAuthCheck.authorized(secret)) {
            return ResponseEntity.status(401).body(Map.of("error", "secret mismatch"));
        }
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("ok", true);
        ok.put("authEnabled", true);
        return ResponseEntity.ok(ok);
    }
}
