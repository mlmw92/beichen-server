package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalExecutor;
import com.inspur.beichen.approval.ApprovalRequest;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 审批执行器接入 Server 升级/回退入口。 */
class UpgradeApprovalExecutorTest {

    @TempDir
    Path tmp;

    private UpgradeManager manager() {
        UpgradeManager m = new UpgradeManager(new UpgradeManager.Config(
                tmp.resolve("upgrades"), tmp.resolve("bin"), tmp.resolve("web"),
                tmp.resolve("agent-dist"), tmp.resolve("deploy/agent-install.sh"),
                3, true, "monitor-server.service", "1.0.0",
                tmp.resolve("application.yml"), List.of()));
        m.setRestarter(() -> { });
        return m;
    }

    private static byte[] webOnlyPackage(String version) throws IOException {
        Map<String, Object> comp = new LinkedHashMap<>();
        comp.put("name", "web");
        comp.put("source", "web");
        comp.put("action", "sync_dir");
        Map<String, Object> mf = new LinkedHashMap<>();
        mf.put("version", version);
        mf.put("components", List.of(comp));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            byte[] manifest = new ObjectMapper().writeValueAsBytes(mf);
            TarArchiveEntry me = new TarArchiveEntry("manifest.json");
            me.setSize(manifest.length);
            tar.putArchiveEntry(me);
            tar.write(manifest);
            tar.closeArchiveEntry();
            byte[] html = ("<html>" + version + "</html>").getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry he = new TarArchiveEntry("web/index.html");
            he.setSize(html.length);
            tar.putArchiveEntry(he);
            tar.write(html);
            tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    private static ApprovalRequest request(String version) {
        ApprovalRequest req = new ApprovalRequest();
        req.kind = ApprovalConfig.ENTRY_SYSTEM_UPGRADE;
        req.requester = "ops1";
        req.title = version == null ? "应用系统升级" : "回退系统到 " + version;
        if (version != null) {
            req.extra = new LinkedHashMap<>();
            req.extra.put("version", version);
            req.extra.put("rollback", "true");
        }
        return req;
    }

    @Test
    void executeAppliesPendingUpgradeAsRequester() throws Exception {
        UpgradeManager m = manager();
        UpgradeTask uploaded = m.upload(webOnlyPackage("1.1.0"));
        ApprovalExecutor executor = new ApprovalExecutor(null, null, null, null, null, null, m);

        String taskId = executor.execute(request(null));

        assertEquals(uploaded.id, taskId);
        assertEquals("success", m.current().status);
        assertEquals("ops1", m.history().get(0).operator);
        assertEquals("apply", m.history().get(0).action);
    }

    @Test
    void executeRollsBackWhenExtraContainsVersion() throws Exception {
        UpgradeManager m = manager();
        m.upload(webOnlyPackage("1.1.0"));
        ApprovalExecutor executor = new ApprovalExecutor(null, null, null, null, null, null, m);

        String taskId = executor.execute(request("1.1.0"));

        assertTrue(taskId.startsWith("rb-"));
        assertEquals("rollback_to", m.history().get(0).action);
        assertEquals("ops1", m.history().get(0).operator);
    }

    @Test
    void executeFailsWhenUpgradeDisabledOrNoPendingPackage() {
        ApprovalExecutor disabled = new ApprovalExecutor(null, null, null, null, null, null,
                UpgradeManager.disabled());
        IllegalStateException err = assertThrows(IllegalStateException.class,
                () -> disabled.execute(request(null)));
        assertEquals("升级功能未启用", err.getMessage());

        ApprovalExecutor executor = new ApprovalExecutor(null, null, null, null, null, null, manager());
        IllegalStateException noPending = assertThrows(IllegalStateException.class,
                () -> executor.execute(request(null)));
        assertEquals("没有待应用的升级包，请先上传", noPending.getMessage());
    }
}
