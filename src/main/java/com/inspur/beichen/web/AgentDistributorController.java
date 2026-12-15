package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.node.AgentUpgradeService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 安装脚本与二进制分发（与 Go 版 agentdist 对齐）：
 * <ul>
 *   <li>{@code GET /install/agent-install.sh} 公开，便于新节点引导；</li>
 *   <li>{@code GET /bin/...} 在启用 Agent 认证时校验 {@code X-Agent-Secret}；</li>
 *   <li>{@code .sha256} 摘要端点始终放行，启用认证时附带 HMAC-SHA256 签名供 Agent 校验完整性。</li>
 * </ul>
 */
@RestController
public class AgentDistributorController {

    /** 安装脚本响应的内容类型。 */
    private static final MediaType SHELL_SCRIPT = MediaType.parseMediaType("text/x-shellscript");

    /** Agent 二进制所在目录（规范化绝对路径，用于限制文件读取范围）。 */
    private final Path binDir;
    /** Agent 安装脚本路径；指向目录时自动补 agent-install.sh。 */
    private final Path scriptPath;
    /** 是否要求下载二进制时携带 X-Agent-Secret。 */
    private final boolean agentAuthEnabled;
    /** 校验下载请求与签名摘要所用的 Agent 共享密钥。 */
    private final String agentSecret;

    /** 从配置读取 binDir、脚本路径与 Agent 认证参数，缺省值分别为 ./dist 与 ./deploy/agent-install.sh。 */
    public AgentDistributorController(LegacyConfig cfg) {
        String bin = cfg == null || cfg.agentBinDir() == null || cfg.agentBinDir().isBlank()
                ? "./dist" : cfg.agentBinDir().trim();
        String script = cfg == null || cfg.agentScriptPath() == null || cfg.agentScriptPath().isBlank()
                ? "./deploy/agent-install.sh" : cfg.agentScriptPath().trim();
        this.binDir = Path.of(bin).toAbsolutePath().normalize();
        this.scriptPath = Path.of(script);
        LegacyConfig.AgentAuth auth = cfg == null ? null : cfg.agentAuth();
        this.agentAuthEnabled = auth != null && auth.enabled();
        this.agentSecret = auth == null || auth.secret() == null ? "" : auth.secret();
    }

    /** 公开提供安装脚本；文件不存在返回 404。 */
    @GetMapping("/install/agent-install.sh")
    public ResponseEntity<?> installScript() {
        Path path = scriptPath;
        if (Files.isDirectory(path)) {
            path = path.resolve("agent-install.sh");
        }
        if (!Files.isRegularFile(path)) {
            return ResponseEntity.status(404).body("not found");
        }
        return fileResponse(path, SHELL_SCRIPT);
    }

    /**
     * 下载 Agent 二进制或 .sha256 摘要。
     *
     * <p>先对路径做 URL 解码与穿越校验，再按架构/历史布局在 binDir 下查找候选文件，
     * 并确认规范化后的路径仍在 binDir 内。二进制下载需要 X-Agent-Secret（启用认证时），
     * .sha256 始终放行并附带 HMAC 签名。</p>
     */
    @GetMapping("/bin/**")
    public ResponseEntity<?> bin(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/bin/")) {
            return ResponseEntity.status(403).body("forbidden");
        }
        String decoded;
        try {
            decoded = UriUtils.decode(uri.substring("/bin/".length()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(403).body("forbidden");
        }
        // 拒绝绝对路径、目录穿越、反斜杠与 NUL 字节
        if (decoded.isEmpty() || decoded.startsWith("/") || decoded.contains("..")
                || decoded.contains("\\") || decoded.indexOf('\0') >= 0) {
            return ResponseEntity.status(403).body("forbidden");
        }
        String clean = Path.of(decoded).normalize().toString().replace('\\', '/');
        if (clean.isEmpty() || clean.equals(".") || clean.startsWith("..") || clean.startsWith("/")) {
            return ResponseEntity.status(403).body("forbidden");
        }

        boolean isSha = clean.endsWith(".sha256");
        String binName = isSha ? clean.substring(0, clean.length() - ".sha256".length()) : clean;
        String arch = "";
        for (String seg : clean.split("/")) {
            if ("amd64".equals(seg) || "arm64".equals(seg) || "arm".equals(seg)) {
                arch = seg;
            }
        }
        // 按优先级尝试：带架构的 agent 文件、agent/linux/<name>、agent/<name>、<name>、linux/<name>
        List<Path> candidates = new ArrayList<>();
        if (!arch.isEmpty()) {
            candidates.add(binDir.resolve("agent").resolve("linux").resolve(arch).resolve("agent"));
        }
        candidates.add(binDir.resolve("agent").resolve("linux").resolve(binName));
        candidates.add(binDir.resolve("agent").resolve(binName));
        candidates.add(binDir.resolve(binName));
        candidates.add(binDir.resolve("linux").resolve(binName));

        Path target = null;
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (!normalized.startsWith(binDir)) {
                continue;
            }
            if (Files.isRegularFile(normalized)) {
                target = normalized;
                break;
            }
        }
        if (target == null) {
            return ResponseEntity.status(404).body("not found");
        }

        if (!isSha && !authorized(request)) {
            return ResponseEntity.status(401).body("unauthorized");
        }
        if (isSha) {
            return checksumResponse(target);
        }
        return fileResponse(target, MediaType.APPLICATION_OCTET_STREAM);
    }

    /** 校验请求头 X-Agent-Secret；认证关闭时直接放行，比较使用常量时间避免时序泄露。 */
    private boolean authorized(HttpServletRequest request) {
        if (!agentAuthEnabled) {
            return true;
        }
        String got = request.getHeader("X-Agent-Secret");
        if (got == null || got.isEmpty() || agentSecret.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(got.getBytes(StandardCharsets.UTF_8),
                agentSecret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 返回文件的 SHA-256 摘要；启用 Agent 认证时额外用 agentSecret 对摘要做 HMAC-SHA256 签名，
     * 响应禁止缓存，避免摘要与文件版本错配。
     */
    private ResponseEntity<?> checksumResponse(Path target) {
        String checksum;
        try {
            checksum = AgentUpgradeService.fileSha256(target);
        } catch (IOException e) {
            return ResponseEntity.status(404).body("not found");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("checksum", checksum);
        if (agentAuthEnabled && !agentSecret.isEmpty()) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(agentSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                body.put("sig", HexFormat.of().formatHex(
                        mac.doFinal(checksum.getBytes(StandardCharsets.UTF_8))));
            } catch (Exception e) {
                return ResponseEntity.status(500).body("internal error");
            }
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store")
                .body(body);
    }

    /** 以流式资源返回文件，附带内容类型、长度与最后修改时间；读取元数据失败返回 404。 */
    private static ResponseEntity<?> fileResponse(Path path, MediaType type) {
        try {
            Resource resource = new FileSystemResource(path);
            return ResponseEntity.ok()
                    .contentType(type)
                    .contentLength(Files.size(path))
                    .lastModified(Files.getLastModifiedTime(path).toMillis())
                    .body(resource);
        } catch (IOException e) {
            return ResponseEntity.status(404).body("not found");
        }
    }
}
