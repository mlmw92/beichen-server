package com.inspur.beichen.node;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Agent 升级服务：最新版本标记文件读取与缺失降级。 */
class AgentUpgradeServiceTest {

    @TempDir
    Path tmp;

    @Test
    void latestVersionReadsTrimmedVersionFile() throws Exception {
        Path versionFile = tmp.resolve("agent").resolve("VERSION");
        Files.createDirectories(versionFile.getParent());
        Files.writeString(versionFile, " 1.45.1 \n", StandardCharsets.UTF_8);
        AgentUpgradeService svc = new AgentUpgradeService(null, tmp, "0.1.0-SNAPSHOT");
        assertEquals("1.45.1", svc.latestVersion());
    }

    @Test
    void latestVersionReturnsEmptyWhenFileMissingOrBlank() throws Exception {
        AgentUpgradeService svc = new AgentUpgradeService(null, tmp, "0.1.0-SNAPSHOT");
        assertEquals("", svc.latestVersion());
        Path versionFile = tmp.resolve("agent").resolve("VERSION");
        Files.createDirectories(versionFile.getParent());
        Files.writeString(versionFile, "   \n", StandardCharsets.UTF_8);
        assertEquals("", svc.latestVersion());
    }

    @Test
    void writeLatestVersionCreatesFileForServer() throws Exception {
        AgentUpgradeService.writeLatestVersion(tmp, " 1.46.0 ");
        assertEquals("1.46.0", Files.readString(tmp.resolve("agent").resolve("VERSION"), StandardCharsets.UTF_8).trim());
    }
}
