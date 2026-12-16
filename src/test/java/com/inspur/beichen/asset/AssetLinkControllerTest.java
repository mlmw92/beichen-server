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
 * 资产关联与拓扑接口测试：关系读写与抑制恢复、关系总览、单资产邻域、
 * 筛选子图以及按请求关联 ID 查变更。
 */
class AssetLinkControllerTest {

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

    private static AuthPrincipal nodeLimited(String... groups) {
        Scope scope = Scope.restricted(List.of(groups));
        return new AuthPrincipal("dev", "dev", List.of(),
                List.of("assets:read", "assets:write"), scope, 0);
    }

    private static AuthPrincipal labelLimited(String key, String value) {
        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1", "g2");
        scope.assetMode = Scope.ASSET_LIMITED;
        scope.assetLabels = List.of(new Scope.AssetScope(key, value));
        return new AuthPrincipal("dev", "dev", List.of(),
                List.of("assets:read", "assets:write"), scope, 0);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return OM.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Asset host(String name, String node, Map<String, String> attrs) {
        return assets.upsertDiscovered(AssetStore.TYPE_HOST, name, name, node, attrs);
    }

    private Asset instance(String key, String node, Map<String, String> attrs) {
        return assets.upsertDiscovered(AssetStore.TYPE_MIDDLEWARE, key, key, node, attrs);
    }

    @Test
    void linksReturnOutAndInDirectionsAndHideOutOfScopePeers() throws Exception {
        Asset web = host("web-01", "web-01", Map.of());
        Asset db = host("db-01", "web-02", Map.of());
        Asset redis = instance("redis:127.0.0.1:6379", "web-01", Map.of());
        assets.linkDiscovered(redis.id, web.id, "runs_on");
        assets.linkDiscovered(redis.id, db.id, "runs_on");

        MvcResult res = mvc.perform(get("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(2))
                .andExpect(jsonPath("$.links[0].direction").value("out"))
                .andExpect(jsonPath("$.links[0].source").value("discovery"))
                .andExpect(jsonPath("$.links[0].fromType").value(AssetStore.TYPE_MIDDLEWARE))
                .andExpect(jsonPath("$.links[0].peerType").value(AssetStore.TYPE_HOST))
                .andExpect(jsonPath("$.suppressed.length()").value(0))
                .andReturn();
        JsonNode links = json(res).get("links");
        assertTrue(links.get(0).has("fromKey"));
        assertTrue(links.get(0).has("toKey"));
        assertTrue(links.get(0).has("createdAt"));

        mvc.perform(get("/api/v1/assets/" + web.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].direction").value("in"))
                .andExpect(jsonPath("$.links[0].peerKey").value("redis:127.0.0.1:6379"));

        AuthPrincipal g1 = nodeLimited("g1");
        mvc.perform(get("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, g1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].peerKey").value("web-01"));

        // 范围外的根资产按不存在返回 404
        mvc.perform(get("/api/v1/assets/" + db.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, g1))
                .andExpect(status().isNotFound());
    }

    @Test
    void linkCreateDeleteRestoreFollowLifecycleAndAudit() throws Exception {
        Asset web = host("web-01", "web-01", Map.of());
        Asset redis = instance("redis:127.0.0.1:6379", "web-01", Map.of());
        assets.linkDiscovered(redis.id, web.id, "runs_on");

        // 人工认领 → manual
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].source").value("manual"));

        // 删除走查询串 → 逻辑删除并留下抑制记录
        mvc.perform(delete("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .param("toType", "host")
                        .param("toKey", "web-01")
                        .param("kind", "runs_on"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(0))
                .andExpect(jsonPath("$.suppressed.length()").value(1))
                .andExpect(jsonPath("$.suppressed[0].peerKey").value("web-01"))
                .andExpect(jsonPath("$.suppressed[0].createdBy").value("admin"));

        // 采集再次上报不复活
        assets.linkDiscovered(redis.id, web.id, "runs_on");
        mvc.perform(get("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(jsonPath("$.links.length()").value(0));

        // 取消抑制 → 采集可重建
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links/restore")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suppressed.length()").value(0));
        assets.linkDiscovered(redis.id, web.id, "runs_on");
        mvc.perform(get("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].source").value("discovery"));

        // direction=in：从主机侧删除入边
        mvc.perform(delete("/api/v1/assets/" + web.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .param("toType", AssetStore.TYPE_MIDDLEWARE)
                        .param("toKey", "redis:127.0.0.1:6379")
                        .param("kind", "runs_on")
                        .param("direction", "in"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(0));
        mvc.perform(get("/api/v1/assets/" + web.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(jsonPath("$.links.length()").value(0));

        // 审计动作
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='asset.link.create'",
                Integer.class));
        assertTrue(jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='asset.link.delete'",
                Integer.class) >= 1);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE category='assets' AND action='asset.link.restore'",
                Integer.class));
    }

    @Test
    void linkWriteValidationRejectsBadInputAndOutOfScopePeer() throws Exception {
        Asset web = host("web-01", "web-01", Map.of());
        Asset db = host("db-01", "web-02", Map.of());
        Asset redis = instance("redis:127.0.0.1:6379", "web-01", Map.of());

        // 未知关系类型 / 缺对端 / 非法方向 / 自关联 → 400
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"nope\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"runs_on\",\"direction\":\"sideways\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"middleware-instance\",\"toKey\":\"redis:127.0.0.1:6379\",\"kind\":\"depends_on\"}"))
                .andExpect(status().isBadRequest());

        // 对端不存在或不在范围 → 404（不区分二者）
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"missing\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, nodeLimited("g1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"db-01\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isNotFound());

        // DELETE 只认查询串：只在请求体里给寻址 → 400
        mvc.perform(delete("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isBadRequest());

        // 对端存在且范围内时可以建立
        mvc.perform(post("/api/v1/assets/" + redis.id + "/links")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toType\":\"host\",\"toKey\":\"web-01\",\"kind\":\"runs_on\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links.length()").value(1));
        assertNotNull(web);
        assertNotNull(db);
    }

    @Test
    void linkStatsAndFilteredTopologyRespectScopeAndValidateParams() throws Exception {
        Asset web = host("web-01", "web-01", Map.of("label.biz", "pay"));
        Asset db = host("db-01", "web-02", Map.of("label.biz", "risk"));
        Asset redis = instance("redis:127.0.0.1:6379", "web-01", Map.of("label.biz", "pay"));
        assets.linkDiscovered(redis.id, web.id, "runs_on");
        assets.linkDiscovered(redis.id, db.id, "runs_on");
        assets.linkManual(web.id, redis.id, "depends_on");

        mvc.perform(get("/api/v1/assets/link-stats")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalLinks").value(3))
                .andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[0].sample.fromKey").isString())
                .andExpect(jsonPath("$.assetsWithoutLinks").isNumber());

        // g2 看不到任何边（两端都必须在范围内）
        mvc.perform(get("/api/v1/assets/link-stats")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, nodeLimited("g2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalLinks").value(0))
                .andExpect(jsonPath("$.groups.length()").value(0));

        // 业务标签范围同样按两端裁剪：biz=pay 只剩 redis→web 与 web→redis
        mvc.perform(get("/api/v1/assets/link-stats")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, labelLimited("biz", "pay")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalLinks").value(2));

        mvc.perform(get("/api/v1/assets/topology").param("kind", "runs_on")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.nodes.length()").value(3))
                .andExpect(jsonPath("$.edges.length()").value(2));

        mvc.perform(get("/api/v1/assets/topology")
                        .param("kind", "runs_on", "depends_on")
                        .param("type", AssetStore.TYPE_HOST)
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));

        mvc.perform(get("/api/v1/assets/topology").param("kind", "nope")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/assets/topology").param("source", "whatever")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());

        // 受限用户只看到范围内两端都可见的边
        mvc.perform(get("/api/v1/assets/topology")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, nodeLimited("g1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
        assertNotNull(db);
    }

    @Test
    void singleAssetTopologyReturnsNeighborhoodWithDepthClampAndScope() throws Exception {
        Asset web = host("web-01", "web-01", Map.of("ip", "10.0.0.1"));
        Asset db = host("db-01", "web-02", Map.of());
        Asset redis = instance("redis:127.0.0.1:6379", "web-01", Map.of());
        Asset replica = instance("redis:127.0.0.1:6380", "web-01", Map.of());
        assets.linkDiscovered(redis.id, web.id, "runs_on");
        assets.linkDiscovered(replica.id, redis.id, "depends_on");
        assets.linkDiscovered(db.id, replica.id, "depends_on");

        mvc.perform(get("/api/v1/assets/" + web.id + "/topology")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.root").value("host|web-01"))
                .andExpect(jsonPath("$.depth").value(2))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.nodes.length()").value(3))
                .andExpect(jsonPath("$.nodes[0].key").value("host|web-01"))
                .andExpect(jsonPath("$.nodes[0].typeTitle").value("主机"))
                .andExpect(jsonPath("$.nodes[0].status").value("online"))
                .andExpect(jsonPath("$.nodes[0].root").value(true))
                .andExpect(jsonPath("$.edges[0].from").isString())
                .andExpect(jsonPath("$.edges[0].to").isString());

        mvc.perform(get("/api/v1/assets/" + web.id + "/topology").param("depth", "9")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.depth").value(3))
                .andExpect(jsonPath("$.nodes.length()").value(4));

        mvc.perform(get("/api/v1/assets/" + web.id + "/topology").param("limit", "2")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.nodes.length()").value(2));

        // 受限用户只看到范围内节点与边（db-01 在 g2）
        mvc.perform(get("/api/v1/assets/" + web.id + "/topology")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, nodeLimited("g1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes.length()").value(3))
                .andExpect(jsonPath("$.edges.length()").value(2));

        mvc.perform(get("/api/v1/assets/" + db.id + "/topology")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, nodeLimited("g1")))
                .andExpect(status().isNotFound());
    }

    @Test
    void changesByRequestReturnsScopedOrderedChangesAndTruncation() throws Exception {
        Asset web = host("web-01", "web-01", Map.of());
        Asset db = host("db-01", "web-02", Map.of());
        assets.setLabels(web.id, Map.of("biz", "pay"), List.of(), "alice", "req-9");
        assets.setLabels(db.id, Map.of("biz", "risk"), List.of(), "alice", "req-9");

        mvc.perform(get("/api/v1/assets/changes").param("requestId", "req-9")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value("req-9"))
                .andExpect(jsonPath("$.changes.length()").value(2))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.changes[0].assetId").isNumber())
                .andExpect(jsonPath("$.changes[0].typeKey").value("host"))
                .andExpect(jsonPath("$.changes[0].naturalKey").value("web-01"))
                .andExpect(jsonPath("$.changes[0].field").value("label:biz"))
                .andExpect(jsonPath("$.changes[0].old").value(""))
                .andExpect(jsonPath("$.changes[0].new").value("pay"));

        mvc.perform(get("/api/v1/assets/changes").param("requestId", "req-9")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, labelLimited("biz", "pay")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changes.length()").value(1))
                .andExpect(jsonPath("$.changes[0].naturalKey").value("web-01"));

        mvc.perform(get("/api/v1/assets/changes").param("requestId", "req-9").param("limit", "1")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changes.length()").value(1))
                .andExpect(jsonPath("$.truncated").value(true));

        mvc.perform(get("/api/v1/assets/changes")
                        .requestAttr(AuthFilter.PRINCIPAL_ATTR, admin))
                .andExpect(status().isBadRequest());
    }
}
