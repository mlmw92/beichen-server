package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostControllerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private HostController controller;

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        for (String metric : List.of("cpu_usage", "mem_used_percent", "load1", "load5", "load15",
                "mem_total_bytes", "mem_used_bytes", "process_total", "tcp_retransmit_rate",
                "disk_total", "disk_used", "network_recv_rate", "network_sent_rate",
                "network_drop_rate", "disk_read_rate", "disk_write_rate",
                "disk_read_iops", "disk_write_iops")) {
            when(vm.queryInstant(any(), eq(metric), any())).thenReturn(List.of());
        }
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<com.inspur.beichen.node.Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(com.inspur.beichen.node.Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        register("h1", "g1");
        register("h2", "g2");
        controller = new HostController(nodes, vm);
    }

    @Test
    void latestUsesGoFieldNamesAndAggregatesAcrossSeries() {
        series("cpu_usage", "h1", 12.345);
        series("cpu_usage", "h2", 44);
        series("disk_total", "h1", 100);
        series("disk_total", "h1", 100);
        series("disk_used", "h1", 75);
        series("disk_used", "h1", 75);
        series("network_recv_rate", "h1", 1.2);
        series("network_recv_rate", "h1", 2.3);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = controller.latest(null);
        @SuppressWarnings("unchecked")
        Map<String, HostController.NodeMetric> metrics =
                (Map<String, HostController.NodeMetric>) body.get("metrics");
        HostController.NodeMetric m1 = metrics.get("h1");
        assertNotNull(m1);
        assertEquals(12.35, m1.cpu);
        assertEquals(75.0, m1.disk);
        assertEquals(3.5, m1.netIn);
        assertEquals(0.0, m1.netOut);
        assertEquals(44.0, metrics.get("h2").cpu);
    }

    @Test
    void latestFiltersRestrictedUserByNodeGroup() {
        series("cpu_usage", "h1", 10);
        series("cpu_usage", "h2", 20);
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = controller.latest(p);
        @SuppressWarnings("unchecked")
        Map<String, HostController.NodeMetric> metrics =
                (Map<String, HostController.NodeMetric>) body.get("metrics");

        assertEquals(1, metrics.size());
        assertTrue(metrics.containsKey("h1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void overviewListsAllVisibleInstancesWithoutMixingGroupsOrProxyNodes() {
        reportInstances("h1", "collect");
        reportInstances("h2", "collect");
        reportInstances("proxy", "hub");
        AuthPrincipal restricted = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);

        // 实例组装后返回 Map 结构（快照元信息 + 指标字段），实例数量与权限范围保持原契约。
        List<Map<String, Object>> all = (List<Map<String, Object>>) controller
                .middleware("redis", null, null, null).get("instances");
        assertEquals(2, all.size());
        List<Map<String, Object>> rAll = (List<Map<String, Object>>) controller
                .middleware("redis", null, null, restricted).get("instances");
        assertEquals(1, rAll.size());

        Map<String, Object> dockerBody = (Map<String, Object>) controller.dockerContainers(null, null, restricted);
        assertEquals(1, ((List<?>) dockerBody.get("containers")).size());
        assertNotNull(dockerBody.get("hosts"), "Docker 接口需同时返回 daemon 主机聚合 hosts");

        assertEquals(1, ((List<?>) controller.middleware("redis", null, "h2", null).get("instances")).size());
        assertEquals(List.of(), controller.middleware("redis", "h2", null, restricted).get("instances"));
        assertEquals(List.of(), ((Map<?, ?>) controller.dockerContainers("missing", null, null)).get("containers"));
        assertEquals(List.of(), ((Map<?, ?>) controller.dockerContainers("missing", null, null)).get("hosts"));
        assertEquals(List.of(), controller.middleware("redis", "", null, null).get("instances"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void middlewareEnrichesInstancesFromTimeSeriesAndScopesByGroup() {
        ReportPayload p1 = new ReportPayload();
        p1.node = "h1";
        p1.group = "g1";
        ReportPayload.MySQLInstance m1 = new ReportPayload.MySQLInstance();
        m1.instance = "db1:3306";
        m1.node = "h1";
        m1.up = true;
        p1.mysqlInstances = List.of(m1);
        nodes.register(p1);

        ReportPayload p2 = new ReportPayload();
        p2.node = "h2";
        p2.group = "g2";
        ReportPayload.MySQLInstance m2 = new ReportPayload.MySQLInstance();
        m2.instance = "db2:3306";
        m2.node = "h2";
        m2.up = true;
        p2.mysqlInstances = List.of(m2);
        nodes.register(p2);

        when(vm.queryInstant(any(), eq("mysql_queries_per_sec"), any())).thenReturn(List.of(
                new Series(Map.of("node", "h1", "instance", "db1:3306"), List.of(new Point(1_765_584_000_000L, 66.6))),
                new Series(Map.of("node", "h2", "instance", "db2:3306"), List.of(new Point(1_765_584_000_000L, 99)))));

        AuthPrincipal restricted = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);
        Map<String, Object> body = controller.middleware("mysql", null, null, restricted);
        List<Map<String, Object>> list = (List<Map<String, Object>>) body.get("instances");
        assertEquals(1, list.size());
        assertEquals("db1:3306", list.get(0).get("instance"));
        assertEquals(66.6, ((Number) list.get(0).get("queriesPerSec")).doubleValue(), 0.001);
        assertNotNull(body.get("clusters"), "MySQL 实例接口需返回 clusters 健康摘要");
    }

    /** 注册一份同时包含 Redis 和 Docker 快照的上报，沿用现有节点的分组。 */
    private ReportPayload reportInstances(String name, String mode) {
        ReportPayload report = new ReportPayload();
        report.node = name;
        report.mode = mode;
        ReportPayload.RedisInstance ri = new ReportPayload.RedisInstance();
        ri.instance = "127.0.0.1:6379";
        ri.node = name;
        report.redisInstances = List.of(ri);
        ReportPayload.DockerInstance di = new ReportPayload.DockerInstance();
        di.instance = "abc123";
        di.node = name;
        report.dockerInstances = List.of(di);
        nodes.register(report);
        return report;
    }

    private void series(String metric, String node, double value) {
        @SuppressWarnings("unchecked")
        List<Series> existing = (List<Series>) mockList(metric);
        List<Series> next = new java.util.ArrayList<>(existing);
        next.add(new Series(Map.of("node", node), List.of(new Point(1_765_584_000_000L, value))));
        when(vm.queryInstant(any(), eq(metric), any())).thenReturn(next);
    }

    private List<Series> mockList(String metric) {
        // Mockito 的 thenReturn(List.of()) 已覆盖所有指标；这里返回当前桩的返回值。
        return vm.queryInstant(null, metric, Map.of());
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
