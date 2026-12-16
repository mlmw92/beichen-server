package com.inspur.beichen.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 资产台账接口契约测试：视图形态、筛选分页、人工维护、生命周期、标签、批量、导出、
 * 标签取值与配置项模型。
 */
class AssetLedgerControllerTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private JdbcTemplate jdbc;
    private AssetStore assets;
    private MockMvc mvc;
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("admin");

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        assets = new AssetStore(jdbc);
        AuditStore audit = new AuditStore(jdbc, null, "");
        AssetController controller = new AssetController(assets, registry(), audit);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private static NodeRegistry registry() {
        Node n1 = new Node();
        n1.hostname = "web-01";
        n1.group = "g1";
        Node n2 = new Node();
        n2.hostname = "web-02";
        n2.group = "g2";
        return new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return List.of(n1, n2);
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
    }

    private static AuthPrincipal limited(String... selectors) {
        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1");
        scope.assetMode = Scope.ASSET_LIMITED;
        scope.assetLabels = java.util.Arrays.stream(selectors)
                .map(s -> s.split("=", 2))
                .map(p -> new Scope.AssetScope(p[0], p[1]))
                .toList();
        return new AuthPrincipal("dev", "dev", List.of(), List.of("assets:read", "assets:write"), scope, 0);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return OM.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void listReturnsAssetViewAndSummaryUsesSameFilter() throws Exception {
        Asset a = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "label.biz", "pay"));
        assets.updateManual(a.id, "", Map.of("owner", "张工"), List.of(), "admin", "req-1");
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("ip", "10.0.0.2", "label.biz", "risk"));

        MvcResult res = mvc.perform(get("/api/v1/assets").param("label", "biz:pay")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.assets[0].displayId").value("ast_" + a.id))
                .andExpect(jsonPath("$.assets[0].status").value("online"))
                .andExpect(jsonPath("$.assets[0].source").value("manual"))
                .andExpect(jsonPath("$.assets[0].owner").value("张工"))
                .andExpect(jsonPath("$.assets[0].labels.biz").value("pay"))
                .andExpect(jsonPath("$.assets[0].values.ip").value("10.0.0.1"))
                .andExpect(jsonPath("$.assets[0].hasDiscovery").value(true))
                .andReturn();
        JsonNode body = json(res);
        assertTrue(body.get("assets").get(0).get("attrs").isArray());
        boolean hasSource = false;
        for (JsonNode attr : body.get("assets").get(0).get("attrs")) {
            if ("ip".equals(attr.get("key").asText())) {
                assertEquals("discovery", attr.get("source").asText());
                hasSource = true;
            }
        }
        assertTrue(hasSource, "属性对比需要逐来源明细");
        assertFalse(body.get("assets").get(0).get("attrs").toString().contains("label.biz"),
                "管理标签不再混进属性列表");

        mvc.perform(get("/api/v1/assets/summary").param("label", "biz:pay")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.missing").value(0))
                .andExpect(jsonPath("$.noOwner").value(0))
                .andExpect(jsonPath("$.conflict").value(0))
                .andExpect(jsonPath("$.changes").value(2))
                .andExpect(jsonPath("$.ignored").value(0));

        mvc.perform(get("/api/v1/assets").param("status", "bogus")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/assets").param("source", "bogus")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/assets").param("ignored", "bogus")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
    }

    @Test
    void restrictedScopeFiltersListAndRejectsOutOfScopeWrites() throws Exception {
        Asset pay = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("label.biz", "pay"));
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("label.biz", "pay"));
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-01",
                Map.of("label.biz", "risk"));
        AuthPrincipal dev = limited("biz=pay");

        mvc.perform(get("/api/v1/assets").requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.assets[0].id").value(pay.id));

        mvc.perform(get("/api/v1/assets/summary").requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        mvc.perform(get("/api/v1/assets/" + pay.id).requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isOk());
        Long otherId = assets.findId(AssetStore.TYPE_HOST, "web-02");
        mvc.perform(get("/api/v1/assets/" + otherId).requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isNotFound());

        // 受限用户必须给归属节点；节点不在范围内 403
        mvc.perform(post("/api/v1/assets").requestAttr(AuthFilter.PRINCIPAL_ATTR, dev)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeKey\":\"host\",\"naturalKey\":\"manual-1\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/assets").requestAttr(AuthFilter.PRINCIPAL_ATTR, dev)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeKey\":\"host\",\"naturalKey\":\"manual-1\",\"node\":\"web-02\"}"))
                .andExpect(status().isForbidden());

        // 标签取值按范围收窄
        mvc.perform(get("/api/v1/assets/label-values").param("key", "biz")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("biz"))
                .andExpect(jsonPath("$.values.length()").value(1))
                .andExpect(jsonPath("$.values[0]").value("pay"));
        mvc.perform(get("/api/v1/assets/label-values").requestAttr(AuthFilter.PRINCIPAL_ATTR, dev))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createUpdateHistoryAndLabelsFollowContract() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/assets")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeKey\":\"host\",\"naturalKey\":\"manual-1\",\"name\":\"机房设备\","
                                + "\"node\":\"web-01\",\"attrs\":{\"owner\":\"alice\"}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.displayId").isString())
                .andExpect(jsonPath("$.status").value("archived"))
                .andExpect(jsonPath("$.source").value("manual"))
                .andExpect(jsonPath("$.hasDiscovery").value(false))
                .andExpect(jsonPath("$.owner").value("alice"))
                .andReturn();
        long id = json(created).get("id").asLong();

        mvc.perform(post("/api/v1/assets")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeKey\":\"host\",\"naturalKey\":\"manual-1\"}"))
                .andExpect(status().isConflict());

        // 无内容更新 400；改节点 400
        mvc.perform(put("/api/v1/assets/" + id).requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/assets/" + id).requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"node\":\"web-02\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/v1/assets/" + id).requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"新名称\",\"attrs\":{\"owner\":\"bob\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("新名称"))
                .andExpect(jsonPath("$.owner").value("bob"));

        // 标签写入/删除及冲突
        mvc.perform(put("/api/v1/assets/" + id + "/labels").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"labels\":{\"env\":\"prod\",\"biz\":\"pay\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels.env").value("prod"));
        mvc.perform(put("/api/v1/assets/" + id + "/labels").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"labels\":{\"env\":\"test\"},\"remove\":[\"env\"]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/assets/" + id + "/labels").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"remove\":[\"env\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels.env").doesNotExist())
                .andExpect(jsonPath("$.labels.biz").value("pay"));

        // 历史记录字段完整
        MvcResult hist = mvc.perform(get("/api/v1/assets/" + id + "/history")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.typeKey").value("host"))
                .andExpect(jsonPath("$.naturalKey").value("manual-1"))
                .andReturn();
        JsonNode records = json(hist).get("records");
        assertTrue(records.isArray());
        assertTrue(records.size() > 0);
        JsonNode labelRecord = null;
        for (JsonNode r : records) {
            if ("label:biz".equals(r.get("field").asText())) {
                labelRecord = r;
                break;
            }
        }
        assertNotNull(labelRecord);
        assertEquals("pay", labelRecord.get("new").asText());
        assertEquals("admin", labelRecord.get("actor").asText());
        assertTrue(labelRecord.has("id"));
        assertTrue(labelRecord.has("requestId"));
    }

    @Test
    void ignoreRestoreAndPurgeReturnExpectedPayloads() throws Exception {
        Asset discovered = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        Asset manual = assets.createManual(AssetStore.TYPE_HOST, "manual-1", "设备", "web-01",
                Map.of(), "admin", "req-1");

        mvc.perform(post("/api/v1/assets/" + discovered.id + "/ignore")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"下线\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ignored").value(true))
                .andExpect(jsonPath("$.ignoreReason").value("下线"))
                .andExpect(jsonPath("$.ignoredBy").value("admin"));
        mvc.perform(post("/api/v1/assets/" + discovered.id + "/restore")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ignored").value(false));

        mvc.perform(post("/api/v1/assets/" + discovered.id + "/purge")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/assets/" + manual.id + "/purge")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purged").value(true))
                .andExpect(jsonPath("$.displayId").value("ast_" + manual.id))
                .andExpect(jsonPath("$.baselineCleared").value(false));
    }

    @Test
    void batchReturnsPerItemResultAndWritesOneAudit() throws Exception {
        Asset a = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01", Map.of());
        Asset b = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02", Map.of());

        MvcResult res = mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + a.id + "," + b.id + "," + a.id + "],\"op\":\"owner\","
                                + "\"owner\":\"alice\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.op").value("owner"))
                .andExpect(jsonPath("$.batch.opLabel").value("转派责任人"))
                .andExpect(jsonPath("$.batch.total").value(2))
                .andExpect(jsonPath("$.batch.ok").value(2))
                .andExpect(jsonPath("$.batch.failed").value(0))
                .andReturn();
        assertEquals("alice", assets.get(a.id).owner());
        assertEquals("alice", assets.get(b.id).owner());
        assertTrue(json(res).get("batch").get("items").get(0).get("ok").asBoolean());

        // 标签批量
        mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + a.id + "],\"op\":\"labels\",\"labels\":{\"env\":\"prod\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.ok").value(1));
        assertEquals("prod", assets.get(a.id).labels.get("env"));

        // 一条都没成功 -> 409 且带 error 与 items
        mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[99999],\"op\":\"restore\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isString())
                .andExpect(jsonPath("$.batch.failed").value(1));

        // 参数校验 400
        mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + a.id + "],\"op\":\"owner\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[],\"op\":\"restore\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/assets/batch")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + a.id + "],\"op\":\"nope\"}"))
                .andExpect(status().isBadRequest());

        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='batch:owner'", Integer.class);
        assertEquals(1, audits, "整批只写一条审计");
    }

    @Test
    void exportReturnsCsvWithBomAndRespectsFilters() throws Exception {
        Asset a = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1", "label.biz", "pay"));
        assets.updateManual(a.id, "", Map.of("owner", "alice"), List.of(), "admin", "req-1");
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("ip", "10.0.0.2"));

        MvcResult res = mvc.perform(get("/api/v1/assets/export").param("label", "biz:pay")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/csv;charset=UTF-8"))
                .andReturn();
        String disposition = res.getResponse().getHeader("Content-Disposition");
        assertNotNull(disposition);
        assertTrue(disposition.startsWith("attachment; filename=assets-"));
        assertTrue(disposition.endsWith(".csv"));
        byte[] raw = res.getResponse().getContentAsByteArray();
        assertEquals((byte) 0xEF, raw[0]);
        assertEquals((byte) 0xBB, raw[1]);
        assertEquals((byte) 0xBF, raw[2]);
        String csv = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        String[] lines = csv.split("\n");
        assertTrue(lines[0].startsWith("资产ID,名称,类型,自然键,归属节点,上报状态,来源,责任人,标签,已忽略,忽略理由,人工值,首次发现,最近上报"));
        assertEquals(2, lines.length, "只导出命中筛选的一条资产（加表头）");
        assertTrue(lines[1].contains("web-01"));
        assertTrue(lines[1].contains("alice"));
        assertTrue(lines[1].contains("biz=pay"));
        assertTrue(lines[1].contains("在线"));

        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='export'", Integer.class);
        assertEquals(1, audits);
    }

    @Test
    void assetTypesModelAndSaveValidate() throws Exception {
        Asset a = assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));

        mvc.perform(get("/api/v1/asset-types").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.types[0].key").value("host"))
                .andExpect(jsonPath("$.types[0].schema.runtimeFieldsDefault").value(true))
                .andExpect(jsonPath("$.types[0].attrs[0].key").value("ip"))
                .andExpect(jsonPath("$.types[0].attrs[0].discovery").value(1));

        mvc.perform(put("/api/v1/asset-types/host").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runtimeFields\":[\"up\"],\"focusFields\":[\"ip\"],"
                                + "\"attrMeta\":{\"ip\":{\"title\":\"IP 地址\",\"kind\":\"text\"}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.types[0].schema.focusFields[0]").value("ip"))
                .andExpect(jsonPath("$.types[0].schema.attrMeta.ip.title").value("IP 地址"));

        mvc.perform(put("/api/v1/asset-types/host").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runtimeFields\":[\"ip\"],\"focusFields\":[\"ip\"]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/asset-types/nope").requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());

        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='asset_model:update'",
                Integer.class);
        assertEquals(1, audits);
        assertNotNull(a);
    }
}
