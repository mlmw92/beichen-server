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

    /** 默认服务版本号，同时作为下发给 Agent 的目标版本。 */
    public static final String VERSION = "0.1.0-SNAPSHOT";
    /** 日志记录器。 */
    private static final Logger LOG = LoggerFactory.getLogger(AgentUpgradeService.class);

    /** 节点注册表，用于下发升级指令。 */
    private final NodeRegistry nodes;
    /** Agent 二进制分发根目录。 */
    private final Path binDir;
    /** 下发给 Agent 的目标版本号。 */
    private final String currentVersion;

    /** 指定节点注册表、分发目录与目标版本；空值回退为 ./dist 与 VERSION。 */
    public AgentUpgradeService(NodeRegistry nodes, Path binDir, String currentVersion) {
        this.nodes = nodes;
        this.binDir = binDir == null ? Path.of("./dist") : binDir;
        this.currentVersion = currentVersion == null || currentVersion.isBlank()
                ? VERSION : currentVersion;
    }

    /** 返回节点架构对应的 Agent 二进制路径：binDir/agent/linux/&lt;arch&gt;/agent。 */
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

    /** 把升级任务加入节点注册表队列，等待 Agent 下次心跳拉取指令。 */
    public void queueUpgrade(String hostname, String targetSha) {
        nodes.requestUpgrade(hostname, targetSha, currentVersion);
    }

    /** 流式计算文件 SHA-256 并返回小写十六进制字符串。 */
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
