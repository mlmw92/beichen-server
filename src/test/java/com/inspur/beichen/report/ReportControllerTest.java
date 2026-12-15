package com.inspur.beichen.report;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.PermissionCatalog;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.inspect.ScopeSnapshot;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 报告接口契约：章节校验、范围折算、调度 503/400/502 与权限点。 */
class ReportControllerTest {

    @TempDir
    Path tmp;

    private static NodeRegistry registry() {
        Node a = new Node();
        a.hostname = "web-01"; a.group = "g1"; a.status = "online";
        Node b = new Node();
        b.hostname = "web-02"; b.group = "g1"; b.status = "online";
        Node c = new Node();
        c.hostname = "db-01"; c.group = "g2"; c.status = "online";
        List<Node> initial = List.of(a, b, c);
        return new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return initial;
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
    }

    private static AuthPrincipal global(String... perms) {
        return new AuthPrincipal("admin", "admin", List.of(PermissionCatalog.ROLE_SUPER_ADMIN),
                List.of(perms), Scope.global(), 0);
    }

    private static AuthPrincipal restricted(String group, String... perms) {
        return new AuthPrincipal("dev", "dev", List.of(), List.of(perms),
                Scope.restricted(List.of(group)), 0);
    }

    private static ReportGenerator generator(Path dir) {
        return new ReportGenerator(null, null, null, dir);
    }

    @Test
    void generateDownloadHistoryDeleteFlow() {
        ReportGenerator gen = generator(tmp.resolve("reports"));
        NodeRegistry nodes = registry();
        ReportController controller = new ReportController(gen, null, nodes);

        AuthPrincipal admin = global("report:read", "report:export");
        ResponseEntity<?> resp = controller.generate(
                new ReportController.GenerateRequest("daily", List.of("hosts")), admin);
        assertEquals(200, resp.getStatusCode().value());
        String id = (String) ((Map<?, ?>) resp.getBody()).get("id");
        assertNotNull(id);

        ResponseEntity<?> download = controller.download(id);
        assertEquals(200, download.getStatusCode().value());
        MediaType ct = download.getHeaders().getContentType();
        assertNotNull(ct);
        assertTrue(ct.equalsTypeAndSubtype(MediaType.TEXT_HTML));
        assertEquals(java.nio.charset.StandardCharsets.UTF_8, ct.getCharset());
        assertTrue(String.valueOf(download.getBody()).contains("系统巡检报告"));

        assertEquals(400, controller.download(null).getStatusCode().value());
        assertEquals(400, controller.download("").getStatusCode().value());
        ResponseEntity<?> missing = controller.download("nope");
        assertEquals(404, missing.getStatusCode().value());
        assertEquals("report not found", ((Map<?, ?>) missing.getBody()).get("error"));

        ResponseEntity<?> hist = controller.history();
        assertEquals(200, hist.getStatusCode().value());
        List<?> reports = (List<?>) ((Map<?, ?>) hist.getBody()).get("reports");
        assertEquals(1, reports.size());
        ReportData.ReportMeta meta = (ReportData.ReportMeta) reports.get(0);
        assertEquals("全部节点（3 台）", meta.scope);
        assertEquals(List.of("hosts"), meta.sections);

        ResponseEntity<?> del = controller.deleteReport(id);
        assertEquals(200, del.getStatusCode().value());
        assertEquals("ok", ((Map<?, ?>) del.getBody()).get("status"));
        assertTrue(gen.history().isEmpty());

        assertEquals(400, controller.deleteReport("").getStatusCode().value());
        assertEquals(400, controller.deleteReport("../x").getStatusCode().value());
    }

    @Test
    void generateRejectsUnknownSectionAndInvalidBody() {
        ReportController controller = new ReportController(generator(tmp.resolve("reports")), null, registry());
        AuthPrincipal admin = global("report:export");

        ResponseEntity<?> bad = controller.generate(
                new ReportController.GenerateRequest("daily", List.of("nope")), admin);
        assertEquals(400, bad.getStatusCode().value());
        assertTrue(String.valueOf(((Map<?, ?>) bad.getBody()).get("error")).contains("未知的报告章节：nope"));

        ResponseEntity<?> empty = controller.generate(null, admin);
        assertEquals(400, empty.getStatusCode().value());
        assertEquals("invalid request body", ((Map<?, ?>) empty.getBody()).get("error"));
    }

    @Test
    void generateSkipsSectionsWithoutPermissionAndNarrowsNodes() {
        ReportGenerator gen = generator(tmp.resolve("reports"));
        ReportController controller = new ReportController(gen, null, registry());
        AuthPrincipal limited = restricted("g1", "report:export");

        ResponseEntity<?> resp = controller.generate(
                new ReportController.GenerateRequest("daily", null), limited);
        assertEquals(200, resp.getStatusCode().value());
        String id = (String) ((Map<?, ?>) resp.getBody()).get("id");
        ReportData.ReportMeta meta = gen.history().get(0);
        assertEquals("指定 2 个节点（2 台在范围内）", meta.scope);
        assertEquals(List.of("资产与配置", "容器与工作负载", "日志"), meta.skipped);
        assertFalse(meta.sections.contains(ReportSections.ASSETS));
        assertFalse(meta.sections.contains(ReportSections.CONTAINER));
        assertFalse(meta.sections.contains(ReportSections.LOGS));
        assertNotNull(id);
    }

    @Test
    void scheduleDisabledReturns503() {
        ReportController controller = new ReportController(generator(tmp.resolve("reports")), null, registry());
        assertEquals(503, controller.scheduleStatus().getStatusCode().value());
        assertEquals(503, controller.saveSchedule(new ReportScheduleConfig(), global("report:export")).getStatusCode().value());
        assertEquals(503, controller.runSchedule(global("report:export")).getStatusCode().value());
        assertEquals("报告调度未启用",
                ((Map<?, ?>) controller.scheduleStatus().getBody()).get("error"));
    }

    @Test
    void scheduleSaveOverridesScopeAndValidatesSections() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        ReportScheduler scheduler = new ReportScheduler(generator(tmp.resolve("reports")), docs, null,
                System::currentTimeMillis);
        ReportController controller = new ReportController(generator(tmp.resolve("reports")), scheduler, registry());

        ReportScheduleConfig forged = new ReportScheduleConfig();
        forged.enabled = true;
        forged.type = "daily";
        forged.intervalHours = 6;
        forged.scope = ScopeSnapshot.limitedNodes(List.of("forged"));
        forged.savedBy = "forged";
        ResponseEntity<?> saved = controller.saveSchedule(forged, global("report:export"));
        assertEquals(200, saved.getStatusCode().value());
        ReportScheduleStatus st = scheduler.status();
        assertTrue(st.config.enabled);
        assertEquals("admin", st.config.savedBy);
        assertEquals(ScopeSnapshot.MODE_ALL, st.config.scope.nodeMode);
        assertNull(st.config.scope.nodes);

        ReportScheduleConfig restrictedCfg = new ReportScheduleConfig();
        restrictedCfg.enabled = true;
        restrictedCfg.scope = ScopeSnapshot.all();
        ResponseEntity<?> saved2 = controller.saveSchedule(restrictedCfg, restricted("g1", "report:export"));
        assertEquals(200, saved2.getStatusCode().value());
        ReportScheduleConfig cfg2 = scheduler.config();
        assertEquals("dev", cfg2.savedBy);
        assertEquals(ScopeSnapshot.MODE_LIMITED, cfg2.scope.nodeMode);
        assertEquals(List.of("web-01", "web-02"), cfg2.scope.nodes);
        assertEquals(ScopeSnapshot.MODE_ALL, cfg2.scope.assetMode);

        ReportScheduleConfig badSection = new ReportScheduleConfig();
        badSection.sections = List.of("nope");
        ResponseEntity<?> bad = controller.saveSchedule(badSection, global("report:export"));
        assertEquals(400, bad.getStatusCode().value());
        assertTrue(String.valueOf(((Map<?, ?>) bad.getBody()).get("error")).contains("未知的报告章节"));

        ResponseEntity<?> noBody = controller.saveSchedule(null, global("report:export"));
        assertEquals(400, noBody.getStatusCode().value());
        assertEquals("请求体解析失败", ((Map<?, ?>) noBody.getBody()).get("error"));

        ResponseEntity<?> status = controller.scheduleStatus();
        assertEquals(200, status.getStatusCode().value());
        assertTrue(status.getBody() instanceof ReportScheduleStatus);
    }

    @Test
    void scheduleStatusJsonDoesNotExposeComputedEmptyField() throws Exception {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        ReportScheduler scheduler = new ReportScheduler(generator(tmp.resolve("reports")), docs, null,
                System::currentTimeMillis);
        ReportController controller = new ReportController(generator(tmp.resolve("reports")), scheduler, registry());
        controller.saveSchedule(new ReportScheduleConfig(), global("report:export"));

        String json = new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(controller.scheduleStatus().getBody());
        assertFalse(json.contains("\"empty\""), "ScopeSnapshot 的 isEmpty() 不应作为字段输出: " + json);
    }

    @Test
    void scheduleRunReturnsRunOr502() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        ReportScheduler scheduler = new ReportScheduler(generator(tmp.resolve("reports")), docs, null,
                System::currentTimeMillis);
        AtomicReference<GenerateOptions> got = new AtomicReference<>();
        scheduler.setGenerate(opts -> {
            got.set(opts);
            return "rpt-1";
        });
        ReportController controller = new ReportController(generator(tmp.resolve("reports")), scheduler, registry());

        ResponseEntity<?> ok = controller.runSchedule(restricted("g1", "report:export"));
        assertEquals(200, ok.getStatusCode().value());
        assertEquals("rpt-1", ((ReportScheduleRun) ok.getBody()).reportId);
        assertEquals("dev", got.get().actor);
        assertEquals(List.of("web-01", "web-02"), got.get().scope.nodes);
        assertTrue(got.get().skipped.containsKey(ReportSections.LOGS));

        scheduler.setGenerate(opts -> {
            throw new IllegalStateException("磁盘只读");
        });
        ResponseEntity<?> fail = controller.runSchedule(global("report:export"));
        assertEquals(502, fail.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) fail.getBody();
        assertEquals("磁盘只读", body.get("error"));
        assertNotNull(body.get("run"));
    }

    @Test
    void permissionAnnotationsMatchContract() throws Exception {
        assertPerm("generate", "report:export");
        assertPerm("download", "report:export");
        assertPerm("history", "report:read");
        assertPerm("deleteReport", "report:export");
        assertPerm("scheduleStatus", "report:read");
        assertPerm("saveSchedule", "report:export");
        assertPerm("runSchedule", "report:export");
    }

    private static void assertPerm(String name, String expected) {
        for (Method m : ReportController.class.getDeclaredMethods()) {
            if (!m.getName().equals(name)) {
                continue;
            }
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, "方法 " + name + " 缺少 @RequirePermission");
            assertEquals(expected, rp.value(), "方法 " + name + " 权限点不符");
            return;
        }
        fail("未找到方法：" + name);
    }
}
