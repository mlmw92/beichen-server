package com.inspur.beichen.node;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Agent 在线升级：目标二进制取 Server 自带 CDN（agentBinDir/agent/linux/&lt;arch&gt;/agent），
 * 以二进制 SHA256 作为升级目标，与 Server 版本号解耦。
 */
public class AgentUpgradeService {

    public static final String VERSION = "0.1.0-SNAPSHOT";
    private static final Logger LOG = LoggerFactory.getLogger(AgentUpgradeService.class);

    private final NodeRegistry nodes;
    private final Path binDir;
    private final String currentVersion;

    public AgentUpgradeService(NodeRegistry nodes, Path binDir, String currentVersion) {
        this.nodes = nodes;
        this.binDir = binDir == null ? Path.of("./dist") : binDir;
        this.currentVersion = currentVersion == null || currentVersion.isBlank()
                ? VERSION : currentVersion;
    }

    public Path binaryPath(Node node) {
        String arch = node == null || node.arch == null ? "" : node.arch;
        return binDir.resolve("agent").resolve("linux").resolve(arch).resolve("agent");
    }

    /** 计算节点架构对应的 CDN 二进制 SHA256；缺失时抛出可直接展示给用户的错误。 */
    public String targetSha(Node node) {
        Path path = binaryPath(node);
        try {
            return fileSha256(path);
        } catch (IOException | RuntimeException e) {
            LOG.warn("CDN 中缺少该架构的 agent 二进制，无法下发升级: node={}, arch={}, bin={}, err={}",
                    node == null ? "" : node.hostname, node == null ? "" : node.arch, path, e.getMessage());
            throw new IllegalArgumentException(
                    "Server CDN 中没有该架构的 agent 二进制，请先在系统升级页上传并应用包含 agent 的升级包");
        }
    }

    public void queueUpgrade(String hostname, String targetSha) {
        nodes.requestUpgrade(hostname, targetSha, currentVersion);
    }

    public static String fileSha256(Path path) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 算法", e);
        }
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
