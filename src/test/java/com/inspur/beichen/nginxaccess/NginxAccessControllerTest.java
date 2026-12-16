package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.TestDb;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.screen.ScreenConfig;
import com.inspur.beichen.screen.ScreenConfigStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Nginx 访问分析接口：窗口汇总、实例状态合并、资源范围过滤与地理分布。 */
class NginxAccessControllerTest {

    private static GeoDb sharedDb;

    private NginxAccessWindow window;
    private VmQueryClient vm;
    private NodeRegistry nodes;
    private ScreenConfigStore screen;
    private NginxAccessController controller;

    @BeforeEach
    void setUp() {
        if (sharedDb == null) {
            sharedDb = new GeoDb("");
        }
        window = new NginxAccessWindow(new Geo(sharedDb), Duration.ofHours(1));
        vm = mock(VmQueryClient.class);
        nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        register("web-01", "g1", "10.0.0.1");
        register("db-01", "g2", "10.0.0.2");
        screen = new ScreenConfigStore(new ConfigDocumentStore(TestDb.newJdbc()));
        controller = new NginxAccessController(window, vm, nodes, screen, () -> "上海");
    }

    private void register(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = ip;
        nodes.register(p);
    }

    private static AuthPrincipal global() {
        return new AuthPrincipal("admin", "admin", List.of(), List.of("middleware:read"), Scope.global(), 0);
    }

    private static AuthPrincipal restricted(String group) {
        return new AuthPrincipal("u1", "u1", List.of(), List.of("middleware:read"),
                Scope.restricted(List.of(group)), 0);
    }

    private void addAccess(String node, String instance, double requests, double bytes) {
        ReportPayload.NginxAccessStat st = new ReportPayload.NginxAccessStat();
        st.node = node;
        st.instance = instance;
        st.periodSec = 60;
        st.requests = requests;
        st.bytes = bytes;
        st.statusCount = Map.of("200", requests);
        st.topUris = List.of();
        st.topIps = List.of();
        window.add(List.of(st));
    }

    private static Series series(String metric, Map<String, String> labels, double value) {
        return new Series(labels, List.of(new Point(1_700_000_000_000L, value)));
    }

    private void stubNginxMetrics() {
        when(vm.queryInstant(isNull(), eq("nginx_instance_up"), any())).thenReturn(List.of(
                series("nginx_instance_up", Map.of("node", "web-01", "instance", "127.0.0.1:80",
                        "name", "edge-nginx", "node_ip", "10.0.0.1"), 1),
                series("nginx_instance_up", Map.of("node", "db-01", "instance", "127.0.0.1:81",
                        "name", "db-nginx"), 0)));
        when(vm.queryInstant(isNull(), eq("nginx_active_connections"), any())).thenReturn(List.of(
                series("nginx_active_connections", Map.of("node", "web-01", "instance", "127.0.0.1:80"), 3.456),
                series("nginx_active_connections", Map.of("node", "db-01", "instance", "127.0.0.1:81"), 1)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void summaryMergesWindowStatsWithInstanceStatusAndScopeFilters() {
        addAccess("web-01", "127.0.0.1:80", 100, 1000);
        addAccess("db-01", "127.0.0.1:81", 40, 400);
        stubNginxMetrics();

        Map<String, Object> body = controller.summary(global());
        assertEquals(140.0, body.get("totalRequests"));
        assertEquals(1400.0, body.get("totalBytes"));
        assertEquals(2.33, body.get("totalRate"));
        assertNotNull(body.get("statusCounts"));
        assertNotNull(body.get("topUris"));
        assertNotNull(body.get("topIps"));
        @SuppressWarnings("unchecked")
        Map<String, NginxAccessWindow.InstanceSummary> summaries =
                (Map<String, NginxAccessWindow.InstanceSummary>) body.get("instanceSummaries");
        assertTrue(summaries.containsKey("web-01|127.0.0.1:80"));
        assertTrue(summaries.containsKey("db-01|127.0.0.1:81"));

        List<NginxAccessController.NginxAccessInstance> instances =
                (List<NginxAccessController.NginxAccessInstance>) body.get("instances");
        assertEquals(2, instances.size());
        NginxAccessController.NginxAccessInstance web = instances.get(0);
        assertEquals("127.0.0.1:80", web.instance);
        assertEquals("web-01", web.node);
        assertEquals("10.0.0.1", web.nodeIp);
        assertEquals("edge-nginx", web.name);
        assertTrue(web.up);
        assertEquals(3.46, web.activeConnections);
        assertEquals(100.0, web.requests);
        assertEquals(1000.0, web.bytes);
        assertEquals(1.67, web.reqRate);

        NginxAccessController.NginxAccessInstance db = instances.get(1);
        assertEquals("10.0.0.2", db.nodeIp, "缺少 node_ip 标签时按节点注册表补齐");
        assertFalse(db.up);
        assertEquals(1.0, db.activeConnections);
        assertEquals(40.0, db.requests);

        // 受限身份只能看到范围内节点上的实例，全局聚合值保持与 Go 版一致
        List<NginxAccessController.NginxAccessInstance> scoped =
                (List<NginxAccessController.NginxAccessInstance>) controller.summary(restricted("g1")).get("instances");
        assertEquals(1, scoped.size());
        assertEquals("web-01", scoped.get(0).node);
    }

    @Test
    @SuppressWarnings("unchecked")
    void summaryDegradesWhenVmQueriesFail() {
        when(vm.queryInstant(isNull(), eq("nginx_instance_up"), any()))
                .thenThrow(new RuntimeException("vm down"));
        when(vm.queryInstant(isNull(), eq("nginx_active_connections"), any()))
                .thenThrow(new RuntimeException("vm down"));
        addAccess("web-01", "127.0.0.1:80", 10, 100);

        Map<String, Object> body = controller.summary(global());
        assertEquals(10.0, body.get("totalRequests"));
        assertTrue(((List<?>) body.get("instances")).isEmpty(), "实例查询失败时返回空列表而非报错");
        assertNotNull(body.get("instanceSummaries"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void geoReturnsPointsDeployPointAndLinesForChinaAndWorld() {
        addAccess("web-01", "127.0.0.1:80", 70, 700);
        ReportPayload.NginxAccessStat st = new ReportPayload.NginxAccessStat();
        st.node = "web-01";
        st.instance = "127.0.0.1:80";
        st.periodSec = 60;
        st.requests = 30;
        st.bytes = 300;
        st.topUris = List.of();
        ReportPayload.IPCount us = new ReportPayload.IPCount();
        us.ip = "8.8.8.8";
        us.requests = 30;
        us.bytes = 300;
        st.topIps = List.of(us);
        window.add(List.of(st));
        // 添加一个国内 IP 的统计，用于验证省份点
        ReportPayload.NginxAccessStat cn = new ReportPayload.NginxAccessStat();
        cn.node = "web-01";
        cn.instance = "127.0.0.1:80";
        cn.periodSec = 60;
        cn.requests = 70;
        cn.bytes = 700;
        cn.topUris = List.of();
        ReportPayload.IPCount cnIp = new ReportPayload.IPCount();
        cnIp.ip = "114.114.114.114";
        cnIp.requests = 70;
        cnIp.bytes = 700;
        cn.topIps = List.of(cnIp);
        window.add(List.of(cn));

        // 中国视图：部署地来自自动探测（屏幕配置留空时）
        Map<String, Object> cnBody = controller.geo("cn", "", global());
        assertEquals("cn", cnBody.get("scope"));
        List<NginxAccessWindow.Point> cnPoints = (List<NginxAccessWindow.Point>) cnBody.get("points");
        assertEquals(1, cnPoints.size());
        assertEquals("江苏", cnPoints.get(0).name);
        List<NginxAccessWindow.Point> cnDeploy = (List<NginxAccessWindow.Point>) cnBody.get("deployPoints");
        assertEquals("上海", cnDeploy.get(0).name);
        List<NginxAccessController.NginxAccessLine> cnLines =
                (List<NginxAccessController.NginxAccessLine>) cnBody.get("lines");
        assertEquals(1, cnLines.size());
        assertEquals("江苏", cnLines.get(0).from);
        assertEquals("上海", cnLines.get(0).to);

        // 屏幕配置显式指定部署地时以配置为准
        ScreenConfig cfg = screen.get();
        cfg.deployLocation = "北京";
        screen.save(cfg);
        Map<String, Object> configured = controller.geo("cn", "", global());
        List<NginxAccessWindow.Point> configuredDeploy =
                (List<NginxAccessWindow.Point>) configured.get("deployPoints");
        assertEquals("北京", configuredDeploy.get(0).name);

        // 世界视图：部署点固定为中国
        Map<String, Object> worldBody = controller.geo("world", "", global());
        assertEquals("world", worldBody.get("scope"));
        List<NginxAccessWindow.Point> worldPoints = (List<NginxAccessWindow.Point>) worldBody.get("points");
        assertEquals(2, worldPoints.size());
        List<NginxAccessWindow.Point> worldDeploy = (List<NginxAccessWindow.Point>) worldBody.get("deployPoints");
        assertEquals("中国", worldDeploy.get(0).name);
        assertEquals("China", worldDeploy.get(0).countryEn);
        List<NginxAccessController.NginxAccessLine> worldLines =
                (List<NginxAccessController.NginxAccessLine>) worldBody.get("lines");
        assertEquals(1, worldLines.size());
        assertEquals("美国", worldLines.get(0).from);
        assertEquals("中国", worldLines.get(0).to);
        assertEquals("China", worldLines.get(0).toEn);

        // 未知 scope 回退 cn
        assertEquals("cn", controller.geo("mars", "", global()).get("scope"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void geoWithInstanceAndEmptyDataReturnsEmptyLists() {
        Map<String, Object> empty = controller.geo("cn", "", global());
        assertTrue(((List<?>) empty.get("points")).isEmpty());
        assertEquals(1, ((List<?>) empty.get("deployPoints")).size());
        assertTrue(((List<?>) empty.get("lines")).isEmpty());

        ReportPayload.NginxAccessStat withIp = new ReportPayload.NginxAccessStat();
        withIp.node = "web-01";
        withIp.instance = "127.0.0.1:80";
        withIp.periodSec = 60;
        withIp.requests = 10;
        withIp.bytes = 100;
        withIp.topUris = List.of();
        ReportPayload.IPCount cnIp = new ReportPayload.IPCount();
        cnIp.ip = "114.114.114.114";
        cnIp.requests = 10;
        cnIp.bytes = 100;
        withIp.topIps = List.of(cnIp);
        window.add(List.of(withIp));
        Map<String, Object> byInstance = controller.geo("cn", "web-01|127.0.0.1:80", global());
        assertEquals(1, ((List<?>) byInstance.get("points")).size());
        Map<String, Object> unknown = controller.geo("cn", "no|such", global());
        assertTrue(((List<?>) unknown.get("points")).isEmpty());
    }

    @Test
    void bothEndpointsRequireMiddlewareReadPermission() {
        for (String name : new String[]{"summary", "geo"}) {
            Method m = null;
            for (Method candidate : NginxAccessController.class.getMethods()) {
                if (candidate.getName().equals(name)) {
                    m = candidate;
                    break;
                }
            }
            assertNotNull(m, "找不到方法 " + name);
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, name + " 缺少 @RequirePermission");
            assertEquals("middleware:read", rp.value());
        }
    }
}
