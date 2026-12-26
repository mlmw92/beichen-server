package com.inspur.beichen.host;

import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 中间件实例指标组装测试：快照元信息 + 时序库最新指标合并为前端各 Tab 与概览契约。 */
class MiddlewareInstanceAssemblerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private MiddlewareInstanceAssembler assembler;
    /** 各指标即时查询桩数据（metric -> series 列表）。 */
    private final Map<String, List<Series>> instantData = new HashMap<>();
    /** GR 等回看窗口查询桩数据（metric -> series 列表）。 */
    private final Map<String, List<Series>> lookbackData = new HashMap<>();

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        when(vm.queryInstant(any(), anyString(), any())).thenAnswer(inv ->
                instantData.getOrDefault(inv.getArgument(1), List.of()));
        when(vm.queryLookback(any(), anyString(), any(), any())).thenAnswer(inv ->
                lookbackData.getOrDefault(inv.getArgument(1), List.of()));
        assembler = new MiddlewareInstanceAssembler(nodes, vm);
    }

    /** 向时序桩中追加一条序列。 */
    private void series(String metric, Map<String, String> labels, long ts, double value) {
        List<Series> list = new ArrayList<>(instantData.getOrDefault(metric, List.of()));
        list.add(new Series(labels, List.of(new Point(ts, value))));
        instantData.put(metric, list);
    }

    /** 向回看窗口桩中追加一条序列。 */
    private void lookbackSeries(String metric, Map<String, String> labels, long ts, double value) {
        List<Series> list = new ArrayList<>(lookbackData.getOrDefault(metric, List.of()));
        list.add(new Series(labels, List.of(new Point(ts, value))));
        lookbackData.put(metric, list);
    }

    /** 注册主机并返回 Node。 */
    private Node registerHost(String hostname, String group, String ip) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
        Node n = nodes.get(hostname).orElseThrow();
        n.ip = ip;
        return n;
    }

    @Test
    void redisMergesLatestUpSampleMetricsClusterGroupAndSlotRanges() {
        registerHost("h1", "g1", "10.0.0.1");
        Map<String, String> upLabelsOld = Map.of("node", "h1", "instance", "127.0.0.1:6379", "group", "rc");
        Map<String, String> upLabelsNew = Map.of("node", "h1", "instance", "127.0.0.1:6379",
                "group", "rc", "name", "r1");
        // 旧序列 up=0 但时间戳更早，不能覆盖最新的 up=1。
        series("redis_instance_up", upLabelsOld, 1000L, 0);
        series("redis_instance_up", upLabelsNew, 2000L, 1);
        series("redis_used_memory", Map.of("node", "h1", "instance", "127.0.0.1:6379"), 2000L, 1073741824);
        series("redis_connected_clients", Map.of("node", "h1", "instance", "127.0.0.1:6379"), 2000L, 42);
        // 集群槽位指标只上报在入口实例上，需按 node|group 聚合到组内全部实例。
        series("redis_cluster_slots_assigned", Map.of("node", "h1", "group", "rc", "instance", "127.0.0.1:6379"),
                1000L, 100);
        series("redis_cluster_slots_assigned", Map.of("node", "h1", "group", "rc", "instance", "127.0.0.1:6379"),
                2000L, 5461);
        series("redis_cluster_slot_range", Map.of("node", "h1", "instance", "127.0.0.1:6379", "range", "5461-10922"),
                2000L, 1);
        series("redis_cluster_slot_range", Map.of("node", "h1", "instance", "127.0.0.1:6379", "range", "0-5460"),
                2000L, 1);

        ReportPayload.RedisInstance snap = new ReportPayload.RedisInstance();
        snap.instance = "127.0.0.1:6379";
        snap.node = "h1";
        snap.name = "r1";
        snap.group = "rc";
        snap.role = "master";
        snap.topology = "cluster";
        snap.version = "7.0";
        snap.up = true;

        List<Map<String, Object>> out = assembler.assemble("redis",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(nodes.get("h1").orElseThrow(),
                        assembler.toMap(snap))));

        assertEquals(1, out.size());
        Map<String, Object> row = out.get(0);
        assertEquals(Boolean.TRUE, row.get("up"));
        assertEquals(1073741824.0, ((Number) row.get("usedMemory")).doubleValue(), 0.001);
        assertEquals(42.0, ((Number) row.get("clients")).doubleValue(), 0.001);
        assertEquals(5461.0, ((Number) row.get("clusterSlotsAssigned")).doubleValue(), 0.001);
        assertEquals("10.0.0.1", row.get("nodeIp"));
        assertEquals(List.of("0-5460", "5461-10922"), row.get("slotRanges"));
    }

    @Test
    void marksSnapshotUpAsFalseWhenNodeOfflineAndNoUpSample() {
        Node host = registerHost("h1", "g1", "10.0.0.1");
        host.status = "offline";
        ReportPayload.NginxInstance snap = new ReportPayload.NginxInstance();
        snap.instance = "127.0.0.1:80";
        snap.node = "h1";
        snap.up = true;

        List<Map<String, Object>> out = assembler.assemble("nginx",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(snap))));
        assertEquals(Boolean.FALSE, out.get(0).get("up"), "Agent 离线后快照遗留 up=true 不能继续显示在线");
    }

    @Test
    void genericMetricsExposeMetricArrayAndScaledValuesAndUptime() {
        Node host = registerHost("h1", "g1", "10.0.0.1");
        ReportPayload.MongoInstance mongo = new ReportPayload.MongoInstance();
        mongo.instance = "m1:27017";
        mongo.node = "h1";
        mongo.topology = "replicaset";
        mongo.up = true;
        series("mongodb_mem_resident_bytes", Map.of("node", "h1", "instance", "m1:27017"), 2000L, 10485760);
        series("mongodb_uptime_seconds", Map.of("node", "h1", "instance", "m1:27017"), 2000L, 3661);

        List<Map<String, Object>> mongoOut = assembler.assemble("mongodb",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(mongo))));
        List<Map<String, Object>> metrics = metricsOf(mongoOut.get(0));
        Map<String, Object> mem = metricEntry(metrics, "mongodb_mem_resident_bytes");
        assertNotNull(mem, "MongoDB 常驻内存必须以 metrics 数组项返回（LightCollectorTab 只读该数组）");
        assertEquals(10.0, ((Number) mem.get("value")).doubleValue(), 0.001);
        assertEquals("MB", mem.get("unit"));
        assertEquals(3661.0, ((Number) mongoOut.get(0).get("uptime")).doubleValue(), 0.001);

        // Nacos 与 RabbitMQ 列配置引用的指标同样要在 metrics 中。
        ReportPayload.NacosInstance nacos = new ReportPayload.NacosInstance();
        nacos.instance = "n1:8848";
        nacos.node = "h1";
        nacos.up = true;
        series("nacos_long_connection", Map.of("node", "h1", "instance", "n1:8848"), 2000L, 33);
        List<Map<String, Object>> nacosOut = assembler.assemble("nacos",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(nacos))));
        assertEquals(33.0, ((Number) metricEntry(metricsOf(nacosOut.get(0)), "nacos_long_connection")
                .get("value")).doubleValue(), 0.001);
        // 无 uptime 指标样本时保留快照自带的 uptime（如 Redis/ClickHouse 快照自带时长）。
        ReportPayload.ClickHouseInstance ch = new ReportPayload.ClickHouseInstance();
        ch.instance = "ch1:9000";
        ch.node = "h1";
        ch.uptimeSeconds = 7200;
        ch.up = true;
        series("clickhouse_queries_running", Map.of("node", "h1", "instance", "ch1:9000"), 2000L, 4);
        List<Map<String, Object>> chOut = assembler.assemble("clickhouse",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(ch))));
        assertNotNull(metricEntry(metricsOf(chOut.get(0)), "clickhouse_queries_running"));

        ReportPayload.RabbitMQInstance rmq = new ReportPayload.RabbitMQInstance();
        rmq.instance = "r1:5672";
        rmq.node = "h1";
        rmq.up = true;
        series("rabbitmq_queue_messages", Map.of("node", "h1", "instance", "r1:5672"), 2000L, 7);
        series("rabbitmq_fd_used", Map.of("node", "h1", "instance", "r1:5672"), 2000L, 12);
        List<Map<String, Object>> rmqOut = assembler.assemble("rabbitmq",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(rmq))));
        assertEquals(7.0, ((Number) metricEntry(metricsOf(rmqOut.get(0)), "rabbitmq_queue_messages")
                .get("value")).doubleValue(), 0.001);
        assertEquals(12.0, ((Number) metricEntry(metricsOf(rmqOut.get(0)), "rabbitmq_fd_used")
                .get("value")).doubleValue(), 0.001);
    }

    @Test
    void mysqlFillsFlatMetricsAndDetectsSplitBrainCluster() {
        Node host = registerHost("h1", "g1", "10.0.0.1");
        ReportPayload.MySQLInstance m1 = mysql("m1:3306", "grp1", "PRIMARY", true);
        ReportPayload.MySQLInstance m2 = mysql("m2:3306", "grp1", "PRIMARY", true);
        series("mysql_queries_per_sec", Map.of("node", "h1", "instance", "m1:3306"), 2000L, 12.345);
        series("mysql_threads_connected", Map.of("node", "h1", "instance", "m1:3306"), 2000L, 8);

        // 两个成员均自报 PRIMARY，单主模式下即多主脑裂；GR 元数据标识单主模式且组视图一致。
        lookbackSeries("mysql_gr_single_primary_mode", Map.of("node", "h1", "instance", "m1:3306"), 2000L, 1);
        lookbackSeries("mysql_gr_single_primary_mode", Map.of("node", "h1", "instance", "m2:3306"), 2000L, 1);
        for (String observer : List.of("m1:3306", "m2:3306")) {
            for (String member : List.of("m1:3306", "m2:3306")) {
                lookbackSeries("mysql_gr_view_member",
                        Map.of("node", "h1", "instance", observer, "member", member), 2000L, 1.0);
            }
        }

        List<Map<String, Object>> rows = assembler.assemble("mysql", List.of(
                new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(m1)),
                new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(m2))));
        assertEquals(12.35, ((Number) rows.get(0).get("queriesPerSec")).doubleValue(), 0.001);
        assertEquals(8.0, ((Number) rows.get(0).get("threadsConnected")).doubleValue(), 0.001);

        List<Map<String, Object>> clusters = assembler.mysqlClusters(rows);
        assertEquals(1, clusters.size());
        Map<String, Object> c = clusters.get(0);
        assertEquals("grp1", c.get("name"));
        assertEquals("single", c.get("mode"));
        assertEquals(2, ((Number) c.get("members")).intValue());
        assertTrue(String.valueOf(c.get("fault")).contains("多主"), "单主模式 2 个主库必须判为脑裂: " + c.get("fault"));
    }

    @Test
    void mysqlHealthySinglePrimaryClusterHasEmptyFault() {
        Node host = registerHost("h1", "g1", "10.0.0.1");
        ReportPayload.MySQLInstance m1 = mysql("m1:3306", "grp1", "PRIMARY", true);
        ReportPayload.MySQLInstance m2 = mysql("m2:3306", "grp1", "SECONDARY", true);
        lookbackSeries("mysql_gr_single_primary_mode", Map.of("node", "h1", "instance", "m1:3306"), 2000L, 1);
        lookbackSeries("mysql_gr_single_primary_mode", Map.of("node", "h1", "instance", "m2:3306"), 2000L, 1);
        for (String observer : List.of("m1:3306", "m2:3306")) {
            for (String member : List.of("m1:3306", "m2:3306")) {
                lookbackSeries("mysql_gr_view_member",
                        Map.of("node", "h1", "instance", observer, "member", member), 2000L, 1.0);
            }
        }

        List<Map<String, Object>> rows = assembler.assemble("mysql", List.of(
                new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(m1)),
                new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(m2))));
        List<Map<String, Object>> clusters = assembler.mysqlClusters(rows);
        assertEquals(1, clusters.size());
        assertEquals("", clusters.get(0).get("fault"));
        assertEquals("single", clusters.get(0).get("mode"));
    }

    @Test
    void dockerFillsContainerMetricsAndDaemonHostSummaryScopedByVisibleNodes() {
        Node host = registerHost("h1", "g1", "10.0.0.1");
        registerHost("h2", "g2", "10.0.0.2");
        ReportPayload.DockerInstance ctr = new ReportPayload.DockerInstance();
        ctr.instance = "abcdef123456";
        ctr.node = "h1";
        ctr.name = "web";
        ctr.image = "nginx";
        ctr.up = true;
        series("docker_container_cpu_percent", Map.of("node", "h1", "instance", "abcdef123456"), 2000L, 23.456);
        series("docker_container_mem_percent", Map.of("node", "h1", "instance", "abcdef123456"), 2000L, 45.5);

        Map<String, String> daemonLabels = Map.of("node", "h1", "instance", "tcp://10.0.0.1:2375", "group", "g1");
        series("docker_containers_total", daemonLabels, 2000L, 5);
        series("docker_containers_running", daemonLabels, 2000L, 3);
        series("docker_images_total", daemonLabels, 2000L, 8);
        series("docker_containers_stopped", daemonLabels, 2000L, 2);

        List<Map<String, Object>> containers = assembler.assemble("docker",
                List.of(new MiddlewareInstanceAssembler.HostSnapshot(host, assembler.toMap(ctr))));
        assertEquals(23.46, ((Number) containers.get(0).get("cpuPercent")).doubleValue(), 0.001);
        assertEquals(45.5, ((Number) containers.get(0).get("memPercent")).doubleValue(), 0.001);

        List<Map<String, Object>> hosts = assembler.dockerHosts(Set.of("h1"));
        assertEquals(1, hosts.size());
        assertEquals("h1", hosts.get(0).get("node"));
        assertEquals(Boolean.TRUE, hosts.get(0).get("up"));
        assertEquals(5.0, ((Number) hosts.get(0).get("containersTotal")).doubleValue(), 0.001);
        assertEquals(3.0, ((Number) hosts.get(0).get("containersRunning")).doubleValue(), 0.001);
        assertEquals(8.0, ((Number) hosts.get(0).get("imagesTotal")).doubleValue(), 0.001);
        assertEquals(2.0, ((Number) hosts.get(0).get("containersStopped")).doubleValue(), 0.001);
        assertTrue(assembler.dockerHosts(Set.of("h2")).isEmpty(), "不可见节点的 Docker daemon 主机不能泄露");
    }

    private static ReportPayload.MySQLInstance mysql(String instance, String group, String role, boolean up) {
        ReportPayload.MySQLInstance m = new ReportPayload.MySQLInstance();
        m.instance = instance;
        m.node = "h1";
        m.group = group;
        m.role = role;
        m.topology = "cluster";
        m.up = up;
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> metricsOf(Map<String, Object> row) {
        Object m = row.get("metrics");
        assertNotNull(m, "实例必须带 metrics 数组");
        return (List<Map<String, Object>>) m;
    }

    private static Map<String, Object> metricEntry(List<Map<String, Object>> metrics, String key) {
        return metrics.stream().filter(m -> key.equals(m.get("key"))).findFirst().orElse(null);
    }
}
