package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Agent 安装脚本与二进制分发：安装脚本公开、二进制受密钥保护、摘要带 HMAC 签名。 */
class AgentDistributorControllerTest {

    @TempDir
    Path tmp;

    private byte[] binary;
    private String sha;
    private Path script;

    @BeforeEach
    void setUp() throws Exception {
        Path bin = tmp.resolve("dist/agent/linux/amd64/agent");
        Files.createDirectories(bin.getParent());
        binary = "fake-agent-binary".getBytes(StandardCharsets.UTF_8);
        Files.write(bin, binary);
        sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binary));
        script = tmp.resolve("deploy/agent-install.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "#!/bin/sh\necho install\n", StandardCharsets.UTF_8);
    }

    private AgentDistributorController controller(boolean authEnabled, String secret) {
        LegacyConfig cfg = new LegacyConfig(":0", null, null, null,
                new LegacyConfig.AgentAuth(authEnabled, secret), null, "", "",
                60, tmp.resolve("dist").toString(), script.toString());
        return new AgentDistributorController(cfg);
    }

    private static MockHttpServletRequest get(String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", uri);
        r.setRequestURI(uri);
        return r;
    }

    private static byte[] bytes(ResponseEntity<?> res) throws Exception {
        Object body = res.getBody();
        if (body instanceof Resource r) {
            try (var in = r.getInputStream()) {
                return in.readAllBytes();
            }
        }
        return String.valueOf(body).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void installScriptIsPublicAndSupportsDirectoryPath() throws Exception {
        ResponseEntity<?> res = controller(false, "").installScript();
        assertEquals(200, res.getStatusCode().value());
        assertArrayEquals(Files.readAllBytes(script), bytes(res));

        Path dirScript = tmp.resolve("script-dir/agent-install.sh");
        Files.createDirectories(dirScript.getParent());
        Files.writeString(dirScript, "#!/bin/sh\necho dir\n", StandardCharsets.UTF_8);
        LegacyConfig cfg = new LegacyConfig(":0", null, null, null,
                new LegacyConfig.AgentAuth(false, ""), null, "", "", 60,
                tmp.resolve("dist").toString(), dirScript.getParent().toString());
        ResponseEntity<?> fromDir = new AgentDistributorController(cfg).installScript();
        assertEquals(200, fromDir.getStatusCode().value());
        assertTrue(new String(bytes(fromDir), StandardCharsets.UTF_8).contains("echo dir"));
    }

    @Test
    void binaryServedByCanonicalAndLegacyPaths() throws Exception {
        AgentDistributorController c = controller(false, "");
        ResponseEntity<?> canonical = c.bin(get("/bin/linux/amd64/agent"));
        assertEquals(200, canonical.getStatusCode().value());
        assertArrayEquals(binary, bytes(canonical));

        ResponseEntity<?> legacy = c.bin(get("/bin/amd64/agent"));
        assertEquals(200, legacy.getStatusCode().value());
        assertArrayEquals(binary, bytes(legacy));

        assertEquals(404, c.bin(get("/bin/linux/arm64/agent")).getStatusCode().value());
    }

    @Test
    void checksumEndpointReturnsChecksumAndHmacSignature() throws Exception {
        AgentDistributorController plain = controller(false, "");
        ResponseEntity<?> res = plain.bin(get("/bin/linux/amd64/agent.sha256"));
        assertEquals(200, res.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) res.getBody();
        assertEquals(sha, body.get("checksum"));
        assertNull(body.get("sig"), "未启用 Agent 认证时不下发签名");

        String secret = "agent-secret";
        AgentDistributorController signed = controller(true, secret);
        ResponseEntity<?> signedRes = signed.bin(get("/bin/linux/amd64/agent.sha256"));
        assertEquals(200, signedRes.getStatusCode().value(), "摘要端点始终放行");
        @SuppressWarnings("unchecked")
        Map<String, Object> signedBody = (Map<String, Object>) signedRes.getBody();
        assertEquals(sha, signedBody.get("checksum"));
        assertEquals(hmac(secret, sha), signedBody.get("sig"));
    }

    @Test
    void binaryRequiresAgentSecretWhenAuthEnabled() throws Exception {
        AgentDistributorController c = controller(true, "agent-secret");
        assertEquals(401, c.bin(get("/bin/linux/amd64/agent")).getStatusCode().value());

        MockHttpServletRequest wrong = get("/bin/linux/amd64/agent");
        wrong.addHeader("X-Agent-Secret", "wrong");
        assertEquals(401, c.bin(wrong).getStatusCode().value());

        MockHttpServletRequest ok = get("/bin/linux/amd64/agent");
        ok.addHeader("X-Agent-Secret", "agent-secret");
        ResponseEntity<?> res = c.bin(ok);
        assertEquals(200, res.getStatusCode().value());
        assertArrayEquals(binary, bytes(res));
    }

    @Test
    void rejectsTraversalAndMissingFiles() {
        AgentDistributorController c = controller(false, "");
        assertEquals(403, c.bin(get("/bin/../server.yaml")).getStatusCode().value());
        assertEquals(403, c.bin(get("/bin/linux/%2e%2e/agent")).getStatusCode().value());
        assertEquals(404, c.bin(get("/bin/linux/riscv64/agent")).getStatusCode().value());
    }

    private static String hmac(String secret, String checksum) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(checksum.getBytes(StandardCharsets.UTF_8)));
    }
}
