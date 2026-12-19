package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Server 自身升级管理器：上传、应用、回退、归档与历史持久化。 */
class UpgradeManagerTest {

    @TempDir
    Path tmp;

    private UpgradeManager.Config config(String currentVersion) {
        return new UpgradeManager.Config(
                tmp.resolve("upgrades"),
                tmp.resolve("bin"),
                tmp.resolve("web"),
                tmp.resolve("agent-dist"),
                tmp.resolve("deploy/agent-install.sh"),
                3, true, "monitor-server.service", currentVersion,
                tmp.resolve("application.yml"), List.of());
    }

    private UpgradeManager manager(String currentVersion) {
        return new UpgradeManager(config(currentVersion));
    }

    private static Map<String, Object> component(String name, String arch, String source,
                                                 String target, String action, String mode) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        if (arch != null) c.put("arch", arch);
        c.put("source", source);
        if (target != null) c.put("target", target);
        c.put("action", action);
        if (mode != null) c.put("mode", mode);
        return c;
    }

    private static Map<String, Object> manifest(String version, String previousMin, String notes,
                                                List<Map<String, Object>> components) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        if (previousMin != null) m.put("previous_version_min", previousMin);
        if (notes != null) m.put("notes", notes);
        m.put("components", components);
        return m;
    }

    private static List<Map<String, Object>> defaultComponents(String arch, String serverContent) {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(component("server", arch, "bin/server/linux/" + arch + "/server",
                "/usr/local/bin/monitor-server", "install_file", "0755"));
        list.add(component("web", null, "web", null, "sync_dir", null));
        list.add(component("agent", arch, "bin/agent/linux/" + arch + "/agent",
                "/var/lib/monitor-server/agent-dist/agent/linux/" + arch + "/agent",
                "install_file", "0755"));
        list.add(component("agent-script", null, "deploy/agent-install.sh",
                "/var/lib/monitor-server/agent-dist/agent-install.sh", "install_file", "0755"));
        return list;
    }

    private static byte[] tarGz(String topPrefix, Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String name = (topPrefix == null ? "" : topPrefix) + e.getKey();
                TarArchiveEntry te = new TarArchiveEntry(name);
                te.setSize(e.getValue().length);
                te.setMode(e.getKey().endsWith(".sh") || e.getKey().endsWith("/server")
                        || e.getKey().endsWith("/agent") ? 0755 : 0644);
                tar.putArchiveEntry(te);
                tar.write(e.getValue());
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private byte[] packageBytes(String version, String arch, String topPrefix,
                                String serverContent, String webContent, String agentContent,
                                String scriptContent) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("manifest.json", new ObjectMapper().writeValueAsBytes(
                manifest(version, null, "发布 " + version, defaultComponents(arch, serverContent))));
        entries.put("bin/server/linux/" + arch + "/server", serverContent.getBytes(StandardCharsets.UTF_8));
        entries.put("web/index.html", webContent.getBytes(StandardCharsets.UTF_8));
        entries.put("bin/agent/linux/" + arch + "/agent", agentContent.getBytes(StandardCharsets.UTF_8));
        entries.put("deploy/agent-install.sh", scriptContent.getBytes(StandardCharsets.UTF_8));
        return tarGz(topPrefix, entries);
    }

    private byte[] packageBytes(String version) throws IOException {
        String arch = UpgradeManager.currentArch();
        return packageBytes(version, arch, "pkg-" + version + "/",
                "new-server-" + version, "new-web-" + version, "new-agent-" + version, "new-script-" + version);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private void seedCurrentInstall(String arch) throws IOException {
        Files.createDirectories(tmp.resolve("bin"));
        Files.createDirectories(tmp.resolve("web"));
        Files.createDirectories(tmp.resolve("agent-dist/agent/linux/" + arch));
        Files.createDirectories(tmp.resolve("deploy"));
        Files.writeString(tmp.resolve("bin/monitor-server"), "old-server", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("web/index.html"), "old-web", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("agent-dist/agent/linux/" + arch + "/agent"), "old-agent", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("deploy/agent-install.sh"), "old-script", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("application.yml"), "server:\n  port: 8080\n", StandardCharsets.UTF_8);
    }

    @Test
    void uploadValidPackageParsesManifestComputesChecksumsAndArchives() throws Exception {
        UpgradeManager m = manager("1.0.0");
        String arch = UpgradeManager.currentArch();
        byte[] pkg = packageBytes("1.1.0");
        UpgradeTask task = m.upload(pkg);

        assertNotNull(task.id);
        assertTrue(task.id.matches("\\d+-[0-9a-f]{8}"), task.id);
        assertEquals("1.1.0", task.version);
        assertEquals("发布 1.1.0", task.notes);
        assertEquals("pending", task.status);
        assertTrue(task.uploadedAt > 0);
        assertEquals(arch, task.serverArch);
        assertTrue(task.serverSize > 0);
        assertTrue(task.webSize > 0);
        assertEquals(List.of(arch), task.agentArches);
        assertEquals(4, task.components.size());
        UpgradeComponent server = task.components.get(0);
        assertEquals("server", server.name);
        assertEquals("sha256:" + sha256("new-server-1.1.0".getBytes(StandardCharsets.UTF_8)), server.checksum);
        assertNull(task.components.get(1).checksum, "目录型 web 组件不计算单文件 checksum");

        assertNotNull(m.current());
        assertEquals(task.id, m.current().id);
        assertTrue(Files.isDirectory(tmp.resolve("upgrades/unpacked").resolve(task.id)));
        assertFalse(Files.exists(tmp.resolve("upgrades/incoming").resolve(task.id + ".tar.gz")));

        List<UpgradeArchiveEntry> archive = m.archive();
        assertEquals(1, archive.size());
        assertEquals("1.1.0", archive.get(0).version);
        assertEquals(pkg.length, archive.get(0).size);
        assertTrue(Files.exists(tmp.resolve("upgrades/archive/1.1.0.tar.gz")));
    }

    @Test
    void uploadRejectsMissingManifestInvalidVersionTraversalAndZipSlip() throws Exception {
        UpgradeManager m = manager("1.0.0");
        String arch = UpgradeManager.currentArch();

        UpgradeException noManifest = assertThrows(UpgradeException.class,
                () -> m.upload(tarGz(null, Map.of("readme.txt", "x".getBytes(StandardCharsets.UTF_8)))));
        assertTrue(noManifest.getMessage().contains("包内缺少 manifest.json"));

        UpgradeException badJson = assertThrows(UpgradeException.class,
                () -> m.upload(tarGz(null, Map.of("manifest.json", "{bad".getBytes(StandardCharsets.UTF_8)))));
        assertTrue(badJson.getMessage().contains("manifest.json 解析失败"));

        Map<String, byte[]> sameVersion = new LinkedHashMap<>();
        sameVersion.put("manifest.json", new ObjectMapper().writeValueAsBytes(
                manifest("1.0.0", null, null, defaultComponents(arch, "x"))));
        sameVersion.put("bin/server/linux/" + arch + "/server", "x".getBytes(StandardCharsets.UTF_8));
        sameVersion.put("web/index.html", "x".getBytes(StandardCharsets.UTF_8));
        sameVersion.put("bin/agent/linux/" + arch + "/agent", "x".getBytes(StandardCharsets.UTF_8));
        sameVersion.put("deploy/agent-install.sh", "x".getBytes(StandardCharsets.UTF_8));
        UpgradeException same = assertThrows(UpgradeException.class, () -> m.upload(tarGz(null, sameVersion)));
        assertTrue(same.getMessage().contains("必须高于当前版本"));

        List<Map<String, Object>> badPathComponents = new ArrayList<>();
        badPathComponents.add(component("server", arch, "../outside", null, "install_file", "0755"));
        Map<String, byte[]> traversal = new LinkedHashMap<>();
        traversal.put("manifest.json", new ObjectMapper().writeValueAsBytes(
                manifest("1.2.0", null, null, badPathComponents)));
        UpgradeException traversalErr = assertThrows(UpgradeException.class,
                () -> m.upload(tarGz(null, traversal)));
        assertTrue(traversalErr.getMessage().contains("manifest 非法路径"));

        List<Map<String, Object>> missingComponents = new ArrayList<>();
        missingComponents.add(component("server", arch, "bin/missing", null, "install_file", "0755"));
        Map<String, byte[]> missing = new LinkedHashMap<>();
        missing.put("manifest.json", new ObjectMapper().writeValueAsBytes(
                manifest("1.2.0", null, null, missingComponents)));
        UpgradeException missingErr = assertThrows(UpgradeException.class, () -> m.upload(tarGz(null, missing)));
        assertTrue(missingErr.getMessage().contains("不存在"));

        Map<String, byte[]> zipSlipEntries = new LinkedHashMap<>();
        zipSlipEntries.put("manifest.json", "{}".getBytes(StandardCharsets.UTF_8));
        zipSlipEntries.put("../evil.txt", "evil".getBytes(StandardCharsets.UTF_8));
        byte[] zipSlip = tarGz(null, zipSlipEntries);
        UpgradeException slipErr = assertThrows(UpgradeException.class, () -> m.upload(zipSlip));
        assertTrue(slipErr.getMessage().contains("非法路径"), slipErr.getMessage());
        assertFalse(Files.exists(tmp.resolve("upgrades/evil.txt")));
        assertFalse(Files.exists(tmp.resolve("upgrades/unpacked/evil.txt")));
    }

    @Test
    void uploadReplacesPreviousPendingAndCleansOldUnpacked() throws Exception {
        UpgradeManager m = manager("1.0.0");
        UpgradeTask first = m.upload(packageBytes("1.1.0"));
        assertTrue(Files.exists(tmp.resolve("upgrades/unpacked").resolve(first.id)));

        UpgradeTask second = m.upload(packageBytes("1.2.0"));
        assertFalse(Files.exists(tmp.resolve("upgrades/unpacked").resolve(first.id)));
        assertTrue(Files.exists(tmp.resolve("upgrades/unpacked").resolve(second.id)));
        assertEquals("1.2.0", m.current().version);
        assertEquals(2, m.archive().size());
    }

    @Test
    void applyAgentOnlyPackageWritesComponentVersionAndDoesNotRestart() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        UpgradeManager m = manager("1.0.0");
        AtomicBoolean restarted = new AtomicBoolean();
        m.setRestarter(() -> restarted.set(true));
        Map<String, Object> agentComp = new LinkedHashMap<>();
        agentComp.put("name", "agent");
        agentComp.put("arch", arch);
        agentComp.put("source", "agent");
        agentComp.put("action", "replace");
        agentComp.put("mode", "0755");
        agentComp.put("version", "1.45.2");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("manifest.json", new ObjectMapper().writeValueAsBytes(
                manifest("9.9.9", null, "agent release", List.of(agentComp))));
        entries.put("agent", "new-agent-1.45.2".getBytes(StandardCharsets.UTF_8));
        m.upload(tarGz("pkg/", entries));

        UpgradeTask task = m.apply("tester");

        assertEquals("success", task.status);
        assertFalse(restarted.get(), "仅替换 agent 不应重启 server");
        assertEquals("1.45.2", Files.readString(tmp.resolve("agent-dist/agent/VERSION")).trim());
        assertEquals("new-agent-1.45.2",
                Files.readString(tmp.resolve("agent-dist/agent/linux/" + arch + "/agent")));
    }

    @Test
    void applyReplacesServerWebAgentAndScriptBacksUpAndRecordsHistory() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        UpgradeManager m = manager("1.0.0");
        AtomicBoolean restarted = new AtomicBoolean();
        m.setRestarter(() -> restarted.set(true));
        UpgradeTask uploaded = m.upload(packageBytes("1.1.0"));

        UpgradeTask task = m.apply("tester");

        assertEquals(uploaded.id, task.id);
        assertEquals("success", task.status);
        assertTrue(task.error == null || task.error.isEmpty());
        assertTrue(restarted.get(), "替换 server 后应触发重启");
        assertEquals("new-server-1.1.0", Files.readString(tmp.resolve("bin/monitor-server")));
        assertEquals("new-web-1.1.0", Files.readString(tmp.resolve("web/index.html")));
        assertEquals("new-agent-1.1.0", Files.readString(tmp.resolve("agent-dist/agent/linux/" + arch + "/agent")));
        assertEquals("1.1.0", Files.readString(tmp.resolve("agent-dist/agent/VERSION")).trim());
        assertEquals("new-script-1.1.0", Files.readString(tmp.resolve("deploy/agent-install.sh")));
        assertFalse(Files.exists(tmp.resolve("upgrades/unpacked").resolve(uploaded.id)), "成功后清理解压目录");

        Path backup;
        try (Stream<Path> backups = Files.list(tmp.resolve("upgrades/backups"))) {
            List<Path> list = backups.toList();
            assertEquals(1, list.size());
            backup = list.get(0);
        }
        assertEquals("old-server", Files.readString(backup.resolve("monitor-server")));
        assertEquals("old-web", Files.readString(backup.resolve("web/index.html")));
        assertEquals("old-agent", Files.readString(backup.resolve("agent-" + arch)));
        assertEquals("old-script", Files.readString(backup.resolve("agent-install.sh")));
        try (Stream<Path> configs = Files.list(backup.resolve("configs"))) {
            List<Path> list = configs.toList();
            assertEquals(1, list.size());
            assertTrue(list.get(0).getFileName().toString().startsWith("application.yml-v1.1.0-"));
            assertEquals("server:\n  port: 8080\n", Files.readString(list.get(0)));
        }

        List<UpgradeHistoryEntry> history = m.history();
        assertEquals(1, history.size());
        UpgradeHistoryEntry entry = history.get(0);
        assertEquals(uploaded.id, entry.id);
        assertEquals("1.1.0", entry.version);
        assertEquals("apply", entry.action);
        assertEquals("tester", entry.operator);
        assertEquals("success", entry.result);
        assertEquals(Boolean.TRUE, entry.agentCDNUpdated);
        assertEquals("success", m.current().status);
    }

    @Test
    void applyRollsBackServerAndWebWhenAnotherComponentFails() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        // 让 agent 目标目录的创建失败：agent/linux/<arch> 位置被普通文件占住
        Files.delete(tmp.resolve("agent-dist/agent/linux/" + arch + "/agent"));
        Files.delete(tmp.resolve("agent-dist/agent/linux/" + arch));
        Files.writeString(tmp.resolve("agent-dist/agent/linux/" + arch), "blocker", StandardCharsets.UTF_8);

        UpgradeManager m = manager("1.0.0");
        AtomicBoolean restarted = new AtomicBoolean();
        m.setRestarter(() -> restarted.set(true));
        UpgradeTask uploaded = m.upload(packageBytes("1.1.0"));

        UpgradeException err = assertThrows(UpgradeException.class, () -> m.apply("tester"));
        assertNotNull(err.task);
        assertEquals("failed", err.task.status);
        assertTrue(err.task.error.contains("创建 agent 目录失败"), err.task.error);
        assertFalse(restarted.get(), "失败时不应重启");
        assertEquals("old-server", Files.readString(tmp.resolve("bin/monitor-server")), "应恢复旧 server");
        assertEquals("old-web", Files.readString(tmp.resolve("web/index.html")), "应恢复旧 web");
        assertEquals("failed", m.current().status);
        assertEquals(err.getMessage(), m.current().error);
        assertTrue(Files.exists(tmp.resolve("upgrades/unpacked").resolve(uploaded.id)), "失败时保留解压目录");

        UpgradeHistoryEntry entry = m.history().get(0);
        assertEquals("failed", entry.result);
        assertEquals("apply", entry.action);
        assertTrue(entry.detail.contains("创建 agent 目录失败"));
    }

    @Test
    void applyWithoutPendingPackageAndNonSystemdRestartFailure() throws Exception {
        UpgradeManager empty = manager("1.0.0");
        UpgradeException noPending = assertThrows(UpgradeException.class, () -> empty.apply("tester"));
        assertEquals("没有待应用的升级包，请先上传", noPending.getMessage());
        assertNull(noPending.task);

        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        UpgradeManager.Config cfg = new UpgradeManager.Config(
                tmp.resolve("upgrades"), tmp.resolve("bin"), tmp.resolve("web"),
                tmp.resolve("agent-dist"), tmp.resolve("deploy/agent-install.sh"),
                3, false, "monitor-server.service", "1.0.0", tmp.resolve("application.yml"), List.of());
        UpgradeManager m = new UpgradeManager(cfg);
        m.upload(packageBytes("1.1.0"));
        UpgradeException restartErr = assertThrows(UpgradeException.class, () -> m.apply("tester"));
        assertNotNull(restartErr.task);
        assertEquals("failed", restartErr.task.status);
        assertTrue(restartErr.task.error.contains("非 systemd 模式暂不支持自动重启，请手动重启 monitor-server"));
        assertEquals("new-server-1.1.0", Files.readString(tmp.resolve("bin/monitor-server")));
        assertEquals("failed", m.history().get(0).result);
    }

    @Test
    void rollbackToArchiveAppliesAndRecordsRollbackHistory() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        UpgradeManager m = manager("1.0.0");
        AtomicBoolean restarted = new AtomicBoolean();
        m.setRestarter(() -> restarted.set(true));
        m.upload(packageBytes("1.1.0"));

        UpgradeTask rb = m.rollbackTo("1.1.0", "rollbacker");
        assertTrue(rb.id.startsWith("rb-"), rb.id);
        assertEquals("success", rb.status);
        assertTrue(restarted.get());
        assertEquals("new-server-1.1.0", Files.readString(tmp.resolve("bin/monitor-server")));
        assertEquals("new-web-1.1.0", Files.readString(tmp.resolve("web/index.html")));
        assertEquals("rollback_to", m.history().get(0).action);
        assertEquals("rollbacker", m.history().get(0).operator);
        try (Stream<Path> unpacked = Files.list(tmp.resolve("upgrades/unpacked"))) {
            assertTrue(unpacked.noneMatch(p -> p.getFileName().toString().startsWith("rb-")),
                    "回退临时解压目录应清理");
        }

        UpgradeException unknown = assertThrows(UpgradeException.class,
                () -> m.rollbackTo("9.9.9", "rollbacker"));
        assertTrue(unknown.getMessage().contains("未找到版本 9.9.9 的归档包，无法回退"));
        assertNull(unknown.task);

        Files.delete(tmp.resolve("upgrades/archive/1.1.0.tar.gz"));
        UpgradeException missing = assertThrows(UpgradeException.class,
                () -> m.rollbackTo("1.1.0", "rollbacker"));
        assertTrue(missing.getMessage().contains("归档包文件缺失"));
    }

    @Test
    void archiveDeleteProtectsCurrentVersionAndPersistsAcrossRestart() throws Exception {
        UpgradeManager m = manager("1.0.0");
        m.upload(packageBytes("1.1.0"));
        m.upload(packageBytes("1.2.0"));
        assertEquals(2, m.archive().size());

        m.deleteArchive("1.1.0");
        assertEquals(1, m.archive().size());
        assertEquals("1.2.0", m.archive().get(0).version);
        assertFalse(Files.exists(tmp.resolve("upgrades/archive/1.1.0.tar.gz")));
        assertThrows(UpgradeException.class, () -> m.deleteArchive("1.1.0"));
        assertThrows(UpgradeException.class, () -> m.deleteArchive(""));

        UpgradeManager restarted = manager("1.0.0");
        assertEquals(1, restarted.archive().size());
        assertEquals("1.2.0", restarted.archive().get(0).version);

        UpgradeManager currentIs11 = manager("1.1.0");
        UpgradeException currentErr = assertThrows(UpgradeException.class,
                () -> currentIs11.deleteArchive("1.1.0"));
        assertTrue(currentErr.getMessage().contains("正在运行"));

        Files.delete(tmp.resolve("upgrades/archive/1.2.0.tar.gz"));
        assertEquals(0, restarted.archive().size(), "归档文件缺失的版本不应出现在列表");
    }

    @Test
    void archiveKeepsAllPackagesUntilDeletedAndNewPrunesUnpacked() throws Exception {
        UpgradeManager m = manager("1.0.0");
        Path src = tmp.resolve("fake-package.tar.gz");
        Files.writeString(src, "fake-upgrade-package", StandardCharsets.UTF_8);
        List<String> versions = List.of("1.0.0", "1.0.1", "1.0.2", "1.0.3", "1.0.4", "1.0.5", "1.0.6");
        for (String v : versions) {
            m.archivePackage(v, src);
        }
        assertEquals(versions.size(), m.archive().size());
        for (String v : versions) {
            assertTrue(Files.exists(tmp.resolve("upgrades/archive/" + v + ".tar.gz")));
        }

        Path leftover = tmp.resolve("upgrades/unpacked/old-residue");
        Files.createDirectories(leftover);
        Files.writeString(leftover.resolve("manifest.json"), "{}", StandardCharsets.UTF_8);
        manager("1.0.0");
        assertFalse(Files.exists(leftover), "启动时应清理 unpacked 残留");
    }

    @Test
    void backupPruningKeepsConfiguredCount() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        Files.createDirectories(tmp.resolve("upgrades/backups/20200101-000001"));
        Files.createDirectories(tmp.resolve("upgrades/backups/20200101-000002"));
        Files.createDirectories(tmp.resolve("upgrades/backups/20200101-000003"));
        UpgradeManager.Config cfg = new UpgradeManager.Config(
                tmp.resolve("upgrades"), tmp.resolve("bin"), tmp.resolve("web"),
                tmp.resolve("agent-dist"), tmp.resolve("deploy/agent-install.sh"),
                2, true, "monitor-server.service", "1.0.0", tmp.resolve("application.yml"), List.of());
        UpgradeManager m = new UpgradeManager(cfg);
        m.setRestarter(() -> { });
        m.upload(packageBytes("1.1.0"));
        m.apply("tester");
        try (Stream<Path> backups = Files.list(tmp.resolve("upgrades/backups"))) {
            assertEquals(2, backups.count(), "仅保留最近 backupKeep 份备份");
        }
        assertFalse(Files.exists(tmp.resolve("upgrades/backups/20200101-000001")));
        assertFalse(Files.exists(tmp.resolve("upgrades/backups/20200101-000002")));
    }

    @Test
    void historyIsReturnedNewestFirstAndPersists() throws Exception {
        String arch = UpgradeManager.currentArch();
        seedCurrentInstall(arch);
        UpgradeManager m = manager("1.0.0");
        m.setRestarter(() -> { });
        m.upload(packageBytes("1.1.0"));
        m.apply("first");
        Thread.sleep(5);
        m.rollbackTo("1.1.0", "second");

        List<UpgradeHistoryEntry> history = m.history();
        assertEquals(2, history.size());
        assertTrue(history.get(0).at >= history.get(1).at);
        assertEquals("rollback_to", history.get(0).action);

        UpgradeManager reloaded = manager("1.0.0");
        assertEquals(2, reloaded.history().size());
    }
}
