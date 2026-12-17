package com.inspur.beichen.security;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.PermissionCatalog;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 安全中心查询、护栏风险与合规矩阵导出接口。 */
class SecurityControllerTest {

    private ConfigDocumentStore docs;
    private SecurityStore security;
    private NodeRegistry nodes;
    private AuditStore audit;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        docs = new ConfigDocumentStore(TestDb.newJdbc());
        security = new SecurityStore(docs, now::get);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        registerNode("web-01", "g1", "10.0.0.1");
        registerNode("web-02", "g1", "10.0.0.2");
        registerNode("db-01", "g2", "10.0.0.3");
    }

    private void registerNode(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private SecurityController controller() {
        return new SecurityController(security, nodes, audit, now::get);
    }

    private static AuthPrincipal global(String... perms) {
        return new AuthPrincipal("admin", "admin", List.of(), List.of(perms), Scope.global(), 0);
    }

    private static AuthPrincipal restricted(String... perms) {
        return new AuthPrincipal("u1", "u1", List.of(), List.of(perms), Scope.restricted(List.of("g1")), 0);
    }

    private static SecurityEvent event(String id, String node, String category, String severity) {
        SecurityEvent e = new SecurityEvent();
        e.id = id;
        e.node = node;
        e.category = category;
        e.severity = severity;
        e.message = "m-" + id;
        e.timestamp = 100;
        return e;
    }

    private static SecurityBaseline baseline(String node, double score, long checkedAt,
                                             SecurityBaselineItem... items) {
        SecurityBaseline b = new SecurityBaseline();
        b.node = node;
        b.score = score;
        b.checkedAt = checkedAt;
        b.items = new ArrayList<>(List.of(items));
        return b;
    }

    private static SecurityBaselineItem item(String key, String name, boolean pass) {
        SecurityBaselineItem it = new SecurityBaselineItem();
        it.key = key;
        it.name = name;
        it.pass = pass;
        return it;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object o) {
        return (List<Map<String, Object>>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<SecurityEvent> eventsOf(Object o) {
        return (List<SecurityEvent>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<SecurityBaseline> baselinesOf(Object o) {
        return (List<SecurityBaseline>) o;
    }

    @Test
    void summaryReturnsAggregatesAndEnabled() {
        security.ingest("web-01", List.of(event("e1", "web-01", "fim", "warning")), null);
        security.ingest("web-01", null, baseline("web-01", 60, 1));
        security.ingest("web-02", null, baseline("web-02", 80, 1));

        ResponseEntity<?> res = controller().summary(global("security:read"));
        assertEquals(200, res.getStatusCode().value());
        Map<String, Object> b = body(res);
        assertEquals(70.0, b.get("score"));
        assertEquals(1, b.get("eventCount"));
        assertEquals(1, b.get("riskNodes"));
        assertEquals(1, b.get("fimChanges"));
        assertEquals(2, b.get("baselineHosts"));
        assertEquals(now.get(), b.get("generatedAt"));
        assertEquals(true, b.get("enabled"));
    }

    @Test
    void eventsNormalizePlaceholdersApplyLimitAndScopeAndBackfillNodeIp() {
        security.ingest("web-01", List.of(
                event("e1", "web-01", "fim", "warning"),
                event("e2", "db-01", "fim", "critical")), null);

        ResponseEntity<?> res = controller().events("undefined", "all", "全部", global("security:read"));
        assertEquals(200, res.getStatusCode().value());
        Map<String, Object> b = body(res);
        assertEquals(true, b.get("enabled"));
        List<SecurityEvent> events = eventsOf(b.get("events"));
        assertEquals(2, events.size(), "undefined/all/全部 占位值视为不过滤");
        assertEquals("10.0.0.3", events.get(0).nodeIp, "NodeIP 缺失按节点补齐");

        ResponseEntity<?> limited = controller().events("1", "undefined", "undefined", global("security:read"));
        assertEquals(1, eventsOf(body(limited).get("events")).size());

        ResponseEntity<?> scoped = controller().events(null, null, null, restricted("security:read"));
        List<SecurityEvent> visible = eventsOf(body(scoped).get("events"));
        assertEquals(1, visible.size());
        assertEquals("web-01", visible.get(0).node);

        ResponseEntity<?> filtered = controller().events("100", "fim", "web-01", global("security:read"));
        assertEquals(1, eventsOf(body(filtered).get("events")).size());
    }

    @Test
    void eventsEnrichSourceLocationFromSourceIpWithGeoLibrary() {
        SecurityEvent cn = event("e-geo-1", "web-01", "ssh_bruteforce", "warning");
        cn.sourceIp = "114.114.114.114";
        SecurityEvent existing = event("e-geo-2", "web-01", "ssh_bruteforce", "warning");
        existing.sourceIp = "8.8.8.8";
        existing.sourceLocation = "已有归属地";
        security.ingest("web-01", List.of(cn, existing), null);

        SecurityController c = controller();
        c.setGeoDb(new com.inspur.beichen.nginxaccess.GeoDb(""));
        List<SecurityEvent> events = eventsOf(body(c.events("100", null, null, global("security:read"))).get("events"));
        SecurityEvent enriched = events.stream().filter(e -> "e-geo-1".equals(e.id)).findFirst().orElseThrow();
        assertEquals("中国 江苏 南京", enriched.sourceLocation);
        SecurityEvent kept = events.stream().filter(e -> "e-geo-2".equals(e.id)).findFirst().orElseThrow();
        assertEquals("已有归属地", kept.sourceLocation, "已有归属地不被覆盖");
    }

    @Test
    void eventsInvalidLimitFallsBackToDefaultHundred() {
        for (int i = 0; i < 120; i++) {
            // 同节点同类别，使用批量避免逐条写库
            if (i == 0) {
                List<SecurityEvent> batch = new ArrayList<>();
                for (int j = 0; j < 120; j++) {
                    batch.add(event("e-" + j, "web-01", "fim", "info"));
                }
                security.ingest("web-01", batch, null);
            }
        }
        assertEquals(100, eventsOf(body(controller().events("abc", null, null, global("security:read"))).get("events")).size());
        assertEquals(100, eventsOf(body(controller().events("5000", null, null, global("security:read"))).get("events")).size());
    }

    @Test
    void baselinesApplyScopeAndEnrichIpAndDisplayName() {
        nodes.setDisplayName("web-01", "Web 主节点");
        security.ingest("web-01", null, baseline("web-01", 60, 1));
        security.ingest("db-01", null, baseline("db-01", 80, 1));

        ResponseEntity<?> res = controller().baselines(restricted("security:read"));
        assertEquals(200, res.getStatusCode().value());
        Map<String, Object> b = body(res);
        assertEquals(true, b.get("enabled"));
        List<SecurityBaseline> list = baselinesOf(b.get("baselines"));
        assertEquals(1, list.size());
        assertEquals("web-01", list.get(0).node);
        assertEquals("10.0.0.1", list.get(0).nodeIp);
        assertEquals("Web 主节点", list.get(0).displayName);
    }

    @Test
    void guardRisksReturnDescriptionNullableEmptyArrayAndScope() {
        security.saveGuardRisks("web-01", List.of(
                new GuardRisk("exec", "/opt/app/bin", "/opt/app/bin/app", "app.service")), true);
        security.saveGuardRisks("web-02", List.of(), true);
        security.saveGuardRisks("db-01", List.of(
                new GuardRisk("persistence", "/etc/cron.d", "/etc/cron.d", "")), true);

        ResponseEntity<?> res = controller().guardRisks(restricted("security:read"));
        assertEquals(200, res.getStatusCode().value());
        Map<String, Object> b = body(res);
        assertEquals(true, b.get("enabled"));
        List<Map<String, Object>> rows = listOf(b.get("nodes"));
        assertEquals(2, rows.size(), "范围外 db-01 隐藏");
        Map<String, Map<String, Object>> byNode = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            byNode.put((String) row.get("node"), row);
        }
        Map<String, Object> web = byNode.get("web-01");
        assertEquals("10.0.0.1", web.get("nodeIp"));
        assertEquals(true, web.get("reported"));
        List<Map<String, Object>> risks = listOf(web.get("risks"));
        assertEquals(1, risks.size());
        assertEquals("exec", risks.get(0).get("kind"));
        assertEquals("/opt/app/bin", risks.get(0).get("allowedDir"));
        assertEquals(new GuardRisk("exec", "/opt/app/bin", "/opt/app/bin/app", "app.service").describe(),
                risks.get(0).get("description"));

        Map<String, Object> clean = byNode.get("web-02");
        assertEquals(true, clean.get("reported"));
        assertNotNull(clean.get("risks"));
        assertTrue(((List<?>) clean.get("risks")).isEmpty(), "空清单应为 [] ");
    }

    @Test
    void exportComplianceMatrixShapeThreeStatesAndFilename() throws Exception {
        security.ingest("web-01", null, baseline("web-01", 60, 1_791_353_871_785L,
                item("ssh_root_login", "SSH root 登录已禁用", true),
                item("firewall_enabled", "防火墙已启用", false)));
        security.ingest("web-02", null, baseline("web-02", 80, 1_791_353_871_785L,
                item("ssh_root_login", "SSH root 登录已禁用", false)));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        req.setRemoteAddr("10.1.1.1");
        ResponseEntity<?> res = controller().exportBaselines(global("security:export"), req);
        assertEquals(200, res.getStatusCode().value());
        assertTrue(res.getHeaders().getContentType().toString().startsWith("text/csv"));
        String disposition = res.getHeaders().getFirst("Content-Disposition");
        assertTrue(disposition.matches("attachment; filename=compliance-matrix-\\d{8}-\\d{6}\\.csv"), disposition);

        byte[] raw = (byte[]) res.getBody();
        assertNotNull(raw);
        assertEquals((byte) 0xEF, raw[0]);
        assertEquals((byte) 0xBB, raw[1]);
        assertEquals((byte) 0xBF, raw[2]);
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        List<List<String>> rows = parseCsv(text);
        assertEquals(3, rows.size());
        assertEquals(List.of("节点", "显示名", "IP", "评分", "检查时间",
                "防火墙已启用(firewall_enabled)", "SSH root 登录已禁用(ssh_root_login)"), rows.get(0));

        List<String> web = rowOf(rows, "web-01");
        String expectTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(1_791_353_871_785L),
                ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertEquals("60", web.get(3), "评分 60 原样带出，不带 .0");
        assertEquals(expectTime, web.get(4));
        assertEquals("未通过", web.get(5));
        assertEquals("通过", web.get(6));

        List<String> db = rowOf(rows, "web-02");
        assertEquals("", db.get(5), "未上报项留空（空 ≠ 未通过）");
        assertEquals("80", db.get(3));

        List<AuditEvent> logs = audit.list(10, null, "security");
        assertEquals(1, logs.size());
        assertEquals("export", logs.get(0).action);
        assertEquals("导出合规矩阵 2 台 × 2 项", logs.get(0).detail);
        assertEquals("admin", logs.get(0).user);
    }

    @Test
    void exportComplianceMatrixMatchesVisibleBaselinesUnderScope() {
        security.ingest("web-01", null, baseline("web-01", 60, 1, item("k1", "项1", true)));
        security.ingest("db-01", null, baseline("db-01", 80, 1, item("k1", "项1", false)));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        ResponseEntity<?> res = controller().exportBaselines(restricted("security:read", "security:export"), req);
        assertEquals(200, res.getStatusCode().value());
        byte[] raw = (byte[]) res.getBody();
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        List<List<String>> rows = parseCsv(text);
        assertEquals(2, rows.size(), "只导出范围内 web-01");
        assertEquals("web-01", rows.get(1).get(0));
    }

    @Test
    void exportRejectsEmptyDataWithActionableMessage() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        ResponseEntity<?> res = controller().exportBaselines(global("security:export"), req);
        assertEquals(400, res.getStatusCode().value());
        assertTrue(((String) body(res).get("error")).contains("还没有安全基线数据"));
    }

    @Test
    void exportNeutralizesFormulaInjectionInAllCells() {
        nodes.setDisplayName("web-01", "=cmd|'/C calc'!A0");
        security.ingest("web-01", null, baseline("web-01", 60, 1, item("k1", "项1", true)));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        ResponseEntity<?> res = controller().exportBaselines(global("security:export"), req);
        byte[] raw = (byte[]) res.getBody();
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        assertTrue(text.contains("'=cmd|'/C calc'!A0"), "公式前缀必须被单引号中和: " + text);
    }

    @Test
    void matrixLimitErrorCoversHostAndCellBounds() {
        assertEquals("", SecurityController.matrixLimitError(2000, 100));
        assertTrue(SecurityController.matrixLimitError(2001, 1).contains("超过单次导出上限"));
        assertTrue(SecurityController.matrixLimitError(2000, 101).contains("超过单次导出上限"));
        assertTrue(SecurityController.matrixLimitError(10, 1).isEmpty());
    }

    @Test
    void exportComplianceMatrixSupportsFullScale2000x100AndSanitizesCells() {
        registerNode("host-0000", "g1", "10.0.0.10");
        registerNode("host-0001", "g1", "10.0.0.11");
        // 大样本：2000 台 × 100 项 = 200000 格，正好等于上限
        for (int h = 0; h < 2000; h++) {
            String node = String.format("host-%04d", h);
            SecurityBaselineItem[] items = new SecurityBaselineItem[100];
            for (int c = 0; c < 100; c++) {
                String key = String.format("check_%03d", c);
                String name = (h == 0 && c == 0) ? "=HYPERLINK(\"http://evil\")" : "检查项 " + c;
                items[c] = item(key, name, (h + c) % 2 == 0);
            }
            security.ingest(node, null, baseline(node, 60 + (h % 40), 1_791_353_871_785L, items));
        }
        nodes.setDisplayName("host-0000", "+SUM(A1:A2)");
        nodes.setDisplayName("host-0001", "@cmd");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        ResponseEntity<?> res = controller().exportBaselines(global("security:export"), req);

        assertEquals(200, res.getStatusCode().value());
        byte[] raw = (byte[]) res.getBody();
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        List<List<String>> rows = parseCsv(text);
        assertEquals(2001, rows.size(), "表头 + 2000 台主机");
        assertEquals(105, rows.get(0).size(), "5 个固定列 + 100 个检查项");
        List<String> first = rows.get(1);
        assertEquals("host-0000", first.get(0));
        assertTrue(first.get(1).startsWith("'+SUM"), "显示名公式注入需消毒: " + first.get(1));
        assertTrue(rows.get(0).get(5).startsWith("'=HYPERLINK"), "检查项名称公式注入需消毒: " + rows.get(0).get(5));
        assertEquals("通过", first.get(5), "第 1 台第 1 项 (0+0 偶数) 通过");
        List<String> second = rowOf(rows, "host-0001");
        assertTrue(second.get(1).startsWith("'@cmd"), "以 @ 开头的显示名需消毒: " + second.get(1));
        assertEquals(2000, rows.stream().filter(r -> r.size() == 105).count() - 1, "每台主机一行均 105 列");
        List<AuditEvent> logs = audit.list(10, null, "security");
        assertEquals(1, logs.size());
        assertEquals("导出合规矩阵 2000 台 × 100 项", logs.get(0).detail);
    }

    @Test
    void exportRejectsMatrixOverHostOrCellLimit() {
        for (int h = 0; h < 2001; h++) {
            String node = String.format("host-%04d", h);
            security.ingest(node, null, baseline(node, 60, 1, item("k1", "项1", true)));
        }
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/security/baselines/export");
        ResponseEntity<?> res = controller().exportBaselines(global("security:export"), req);
        assertEquals(400, res.getStatusCode().value());
        assertTrue(((String) body(res).get("error")).contains("超过单次导出上限"));
    }

    @Test
    void sanitizeCSVCellNeutralizesAllFormulaPrefixes() {
        assertEquals("'=1+1", SecurityController.sanitizeCSVCell("=1+1"));
        assertEquals("'+1", SecurityController.sanitizeCSVCell("+1"));
        assertEquals("'-1", SecurityController.sanitizeCSVCell("-1"));
        assertEquals("'@x", SecurityController.sanitizeCSVCell("@x"));
        assertEquals("'\t1", SecurityController.sanitizeCSVCell("\t1"));
        assertEquals("'\r1", SecurityController.sanitizeCSVCell("\r1"));
        assertEquals("正常文本", SecurityController.sanitizeCSVCell("正常文本"));
        assertEquals("", SecurityController.sanitizeCSVCell(null));
    }

    @Test
    void permissionAnnotationsMatchPermissionMatrix() throws Exception {
        Map<String, String> expected = Map.of(
                "summary", "security:read",
                "events", "security:read",
                "baselines", "security:read",
                "exportBaselines", "security:export",
                "guardRisks", "security:read");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            Method m = findMethod(SecurityController.class, e.getKey());
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, e.getKey() + " 缺少 @RequirePermission");
            assertEquals(e.getValue(), rp.value());
            assertTrue(PermissionCatalog.allKeys().contains(e.getValue()), "权限点应在目录中");
        }
    }

    private static Method findMethod(Class<?> c, String name) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError("missing method " + name);
    }

    private static List<String> rowOf(List<List<String>> rows, String node) {
        for (List<String> r : rows.subList(1, rows.size())) {
            if (!r.isEmpty() && r.get(0).equals(node)) {
                return r;
            }
        }
        throw new AssertionError("missing row " + node);
    }

    /** 最小 RFC4180 CSV 解析，用于断言导出内容。 */
    private static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else if (c != '\r') {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }
}
