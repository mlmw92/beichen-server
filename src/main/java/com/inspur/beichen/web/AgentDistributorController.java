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

    private static final MediaType SHELL_SCRIPT = MediaType.parseMediaType("text/x-shellscript");

    private final Path binDir;
    private final Path scriptPath;
    private final boolean agentAuthEnabled;
    private final String agentSecret;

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
