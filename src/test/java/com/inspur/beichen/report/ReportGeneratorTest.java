package com.inspur.beichen.report;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.inspect.ScopeLabel;
import com.inspur.beichen.inspect.ScopeSnapshot;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.security.SecurityBaseline;
import com.inspur.beichen.security.SecurityEvent;
import com.inspur.beichen.security.SecurityStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 巡检报告生成、渲染、范围与三域章节。 */
class ReportGeneratorTest {

    @TempDir
    Path tmp;

    private static ScopeSnapshot allScope() {
        return ScopeSnapshot.all();
    }

    private static NodeRegistry registry(Node... nodes) {
        List<Node> initial = List.of(nodes);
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

    private static Node node(String name, String group, String status, long lastSeen) {
        Node n = new Node();
        n.hostname = name;
        n.group = group;
        n.status = status;
        n.lastSeen = lastSeen;
        n.ip = "10.0.0.1";
        n.os = "linux";
        return n;
    }

    private static ReportMetrics metrics(Map<String, List<Series>> allLatest,
                                         Map<String, List<Series>> ranges) {
        return new ReportMetrics() {
            @Override
            public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                           long startMs, long endMs, long stepMs) {
                return ranges.getOrDefault(node + "|" + metric, List.of());
            }

            @Override
            public List<Series> queryAllLatest(String metric, Map<String, String> labels) {
                List<Series> list = allLatest.get(metric);
                if (list == null) {
                    return List.of();
                }
                if (labels == null || !labels.containsKey("node")) {
                    return list;
                }
                String node = labels.get("node");
                List<Series> out = new ArrayList<>();
                for (Series s : list) {
                    if (node.equals(s.labels().get("node"))) {
                        out.add(s);
                    }
                }
                return out;
            }
        };
    }

    private static Series series(Map<String, String> labels, double... values) {
        List<Point> pts = new ArrayList<>();
        long t = 1_700_000_000_000L;
        for (double v : values) {
            pts.add(new Point(t, v));
            t += 3_600_000L;
        }
        return new Series(labels, pts);
    }

    @Test
    void sectionsAndPermissionsMatchContract() {
        for (String id : ReportSections.ALL) {
            assertTrue(ReportSections.valid(id), "内置章节应合法：" + id);
            assertFalse(ReportSections.title(id).isBlank());
        }
        assertFalse(ReportSections.valid("nope"));
        assertEquals("logs:read", ReportSections.permission(ReportSections.LOGS));
        assertEquals("assets:read", ReportSections.permission(ReportSections.ASSETS));
        assertEquals("container:read", ReportSections.permission(ReportSections.CONTAINER));
        assertEquals("", ReportSections.permission(ReportSections.HOSTS));
        assertNull(ReportSections.normalize(List.of(" ", "")));
        assertEquals(List.of("hosts", "logs"),
                ReportSections.normalize(List.of(" hosts ", "logs", "hosts", "")));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ReportSections.normalize(List.of("hosts", "nope")));
        assertTrue(ex.getMessage().contains("未知的报告章节：nope"));
    }

    @Test
    void scopeCoversAndDesc() {
        assertTrue(ReportGenerator.scopeCovers(allScope(), "any"));
        ScopeSnapshot limited = ScopeSnapshot.limitedNodes(List.of("web-01"));
        assertTrue(ReportGenerator.scopeCovers(limited, "web-01"));
        assertFalse(ReportGenerator.scopeCovers(limited, "web-02"));
        assertEquals("全部节点（3 台）", ReportGenerator.scopeDesc(allScope(), 3));
        assertEquals("指定 1 个节点（1 台在范围内）", ReportGenerator.scopeDesc(limited, 1));
        assertTrue(ScopeSnapshot.limitedNodes(List.of()).isEmpty());
    }

    @Test
    void selectedSemantics() {
        GenerateOptions opts = new GenerateOptions("daily", List.of(ReportSections.HOSTS, ReportSections.LOGS),
                allScope(), Map.of(), "alice");
        assertTrue(opts.selected(ReportSections.HOSTS));
        assertFalse(opts.selected(ReportSections.CONTAINER));
        assertTrue(new GenerateOptions().selected(ReportSections.LOGS), "空 Sections 应为全选");
    }

    @Test
    void renderSmokeContainsSectionsAndNoTemplateTokens() {
        ReportData.NodeStat n1 = new ReportData.NodeStat();
        n1.name = "node-a"; n1.ip = "10.0.0.1"; n1.group = "g1"; n1.status = "online";
        n1.health = "healthy"; n1.healthScore = 96; n1.cpuAvg = 30; n1.cpuMax = 42;
        n1.memAvg = 40; n1.memMax = 55; n1.diskAvg = 20; n1.diskMax = 30; n1.loadAvg = 1.2;
        n1.lastSeen = 1_754_179_200_000L;
        n1.netIfaces.add(new ReportData.NetIfaceStat("eth0", 1.5, 0.8, 0.01));
        n1.diskIO.add(new ReportData.DiskIOStat("sda", 10, 5, 100, 50));
        n1.partitions.add(new ReportData.DiskPartStat("/", "sda1", "ext4", 55, 50, 100));
        n1.processes.add(new ReportData.ProcStat(123, "java", 12.5, 8.2));

        ReportData.NodeStat n2 = new ReportData.NodeStat();
        n2.name = "node-b"; n2.ip = "10.0.0.2"; n2.group = "g1"; n2.status = "online";
        n2.health = "warning"; n2.healthScore = 70; n2.cpuAvg = 60; n2.cpuMax = 78;
        n2.memAvg = 70; n2.memMax = 82; n2.diskAvg = 40; n2.diskMax = 60; n2.loadAvg = 5.1;
        n2.lastSeen = 1_754_179_200_000L;

        List<ReportData.HostTrend> trends = List.of(
                new ReportData.HostTrend("node-a",
                        List.of(new ReportData.LinePoint(1, 10), new ReportData.LinePoint(2, 20)),
                        List.of(new ReportData.LinePoint(1, 30)), List.of()),
                new ReportData.HostTrend("node-b", List.of(), List.of(), List.of()));

        ReportData data = new ReportData();
        data.period = "2026-08-02 00:00 ~ 2026-08-03 00:00";
        data.generatedAt = 1_754_179_200_000L;
        data.summary = new ReportData.Summary();
        data.summary.total = 2; data.summary.online = 2; data.summary.offline = 0;
        data.summary.cpuAvg = 40; data.summary.cpuMax = 60; data.summary.memAvg = 50;
        data.summary.memMax = 70; data.summary.diskAvg = 30; data.summary.diskMax = 55;
        data.charts = ReportCharts.buildCharts(List.of(n1, n2), trends);
        data.nodes = List.of(n1, n2);
        data.middleware.add(new ReportData.MwInstance());
        ReportData.MwInstance mw = data.middleware.get(0);
        mw.type = "redis"; mw.node = "node-a"; mw.instance = "cache-1"; mw.role = "master";
        mw.topology = "单机"; mw.up = true; mw.connUsed = 120; mw.connMax = 1000; mw.connPct = 12;
        mw.respTime = 0.8; mw.memPct = 45; mw.memUsedMb = 256; mw.hitRate = 98.5;
        mw.throughput = 12000; mw.status = "healthy";
        mw.trend.add(new ReportData.LinePoint(1, 100));
        mw.trend.add(new ReportData.LinePoint(2, 130));

        ReportData.Finding f1 = new ReportData.Finding();
        f1.severity = "critical"; f1.category = "中间件"; f1.resource = "redis/cache-2";
        f1.title = "Redis 内存使用率偏高"; f1.detail = "实例 cache-2 内存使用率 92%。";
        f1.impact = "命中率下降。"; f1.suggestion = "上调 maxmemory。";
        ReportData.Finding f2 = new ReportData.Finding();
        f2.severity = "warning"; f2.category = "主机资源"; f2.resource = "node-b";
        f2.title = "CPU 使用率偏高"; f2.detail = "node-b 峰值 78%。";
        f2.impact = "响应变慢。"; f2.suggestion = "排查高 CPU 进程。";
        data.findings = List.of(f1, f2);

        data.conclusion = new ReportData.Conclusion();
        data.conclusion.rating = "预警"; data.conclusion.ratingClass = "critical";
        data.conclusion.score = 83; data.conclusion.totalFindings = 2;
        data.conclusion.severityCounts = Map.of("critical", 1, "warning", 1, "info", 0);
        data.conclusion.topRisks = List.of("[redis/cache-2] Redis 内存使用率偏高");
        data.conclusion.summary = "本周期共纳管 2 台主机（在线 2）。";

        data.comparison = new ReportData.Comparison();
        data.comparison.onlineRate = 100; data.comparison.prevOnlineRate = 90;
        data.comparison.cpuAvg = 40; data.comparison.prevCpuAvg = 45;
        data.comparison.healthScore = 83; data.comparison.prevHealthScore = 80;

        data.scope.actor = "alice";
        data.scope.desc = "指定 2 个节点（1 台在范围内）";
        data.scope.nodes = 1;
        data.scope.sections = List.of("hosts");
        data.skipped.add(new ReportData.SkippedSection("logs", "日志", "缺少 logs:read 权限"));

        String html = ReportRenderer.render(data);
        assertTrue(html.contains("<svg"), "应包含内联 SVG 图表");
        assertTrue(html.contains("巡检发现"), "应包含巡检发现章节");
        assertTrue(html.contains("中间件监控明细"));
        assertTrue(html.contains("cache-2"));
        assertTrue(html.contains("生成者"));
        assertTrue(html.contains("alice"));
        assertTrue(html.contains("覆盖范围"));
        assertTrue(html.contains("已跳过章节"));
        assertTrue(html.contains("缺少 logs:read 权限"));
        assertTrue(html.contains("巡检结论与健康评级"));
        assertTrue(html.contains("环比对比"));
        assertTrue(html.contains("主机网络、磁盘 IO 与进程深化"));
        assertTrue(html.contains("Top 进程"));
        assertFalse(html.contains("{{") || html.contains("}}"), "不得残留未处理模板标记");
    }

    @Test
    void renderShowsAssetsContainerAndLogsSections() {
        ReportData data = new ReportData();
        data.period = "p";
        data.generatedAt = 1_700_000_000_000L;
        data.assets = new ReportData.AssetsSection();
        data.assets.total = 12; data.assets.missing = 1; data.assets.changes = 9;
        data.assets.changeWindowDays = 7; data.assets.linksTotal = 5; data.assets.noLinkAssets = 6;
        data.assets.linkGroups.add(new ReportData.AssetLinkGroup("host", "runs_on", "pod", "discovered", 5));
        data.assets.inspect = new ReportData.AssetInspectInfo();
        data.assets.inspect.at = 1_700_000_000_000L; data.assets.inspect.assets = 12;
        data.assets.inspect.findings = 3;
        data.assets.inspect.byLevel = new LinkedHashMap<>(Map.of("warning", 3));
        data.assets.inspect.sampled = 3;

        data.container = new ReportData.ContainerSection();
        data.container.snapshotNote = "当前快照：容器指标与集群清单都是即时查询。";
        data.container.clustersTotal = 2; data.container.clustersUp = 1;
        data.container.nodesTotal = 5; data.container.nodesReady = 4;
        data.container.podsTotal = 30; data.container.podsRunning = 25;
        data.container.podsPending = 2; data.container.podsFailed = 1; data.container.podsAbnormal = 5;
        data.container.workloads.add(new ReportData.ContainerWorkloadStat("Deployment", 6, 1));
        data.container.clusters.add(new ReportData.ContainerCluster("vm-1", "k3s-dev", "k3s-dev", "v1.30", "", true));
        data.container.clusters.add(new ReportData.ContainerCluster("vm-2", "k3s-x", "k3s-x", "", "", false));
        data.container.assetCounts = new LinkedHashMap<>(Map.of("pod", 12, "workload", 3));

        data.logs = new ReportData.LogsSection();
        data.logs.backend = "local";
        data.logs.scanBudgetMb = 64; data.logs.scanBudgetLines = 200000;
        data.logs.sources = 3; data.logs.nodes = 4;
        data.logs.oldestDay = "2026-10-01"; data.logs.newestDay = "2026-10-08";
        data.logs.notes.add("本地后端按天分片");

        String html = ReportRenderer.render(data);
        for (String want : List.of("资产与配置", "关系总览", "最近一次配置巡检", "不含属性值与差异明细",
                "容器与工作负载", "当前快照", "Deployment", "台账中的容器类资产",
                "日志", "单次扫描预算", "本地后端按天分片", "本章不含日志正文")) {
            assertTrue(html.contains(want), "报告应包含：" + want);
        }
    }

    @Test
    void collectSecurityInitializesLowScoresAndRespectsScope() {
        SecurityStore store = new SecurityStore(new ConfigDocumentStore(TestDb.newJdbc()));
        SecurityBaseline low = new SecurityBaseline();
        low.node = "node-low-score"; low.score = 65; low.checkedAt = 1_700_000_000_000L;
        SecurityBaseline other = new SecurityBaseline();
        other.node = "node-other"; other.score = 90; other.checkedAt = 1_700_000_000_000L;
        store.ingest("node-low-score", null, low);
        store.ingest("node-other", null, other);

        ReportGenerator g = new ReportGenerator(registry(), null, store, tmp.resolve("reports"),
                () -> 1_700_000_000_000L);
        ReportData.SecuritySection sec = g.collectSecurity(allScope(), 0, 1_800_000_000_000L);
        assertNotNull(sec);
        assertEquals(65.0, sec.lowScores.get("node-low-score"));
        assertEquals(1, sec.lowScoreNodes);
        assertTrue(sec.hasData);
        assertEquals(2, sec.nodeCount);

        ReportData.SecuritySection narrowed = g.collectSecurity(
                ScopeSnapshot.limitedNodes(List.of("node-low-score")), 0, 1_800_000_000_000L);
        assertEquals(1, narrowed.nodeCount);
        assertTrue(narrowed.lowScores.containsKey("node-low-score"));
        assertFalse(narrowed.lowScores.containsKey("node-other"));
    }

    @Test
    void collectSecurityFiltersEventsByWindowScopeAndCapsAt20() {
        SecurityStore store = new SecurityStore(new ConfigDocumentStore(TestDb.newJdbc()));
        long now = 1_700_000_000_000L;
        List<SecurityEvent> events = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            SecurityEvent e = new SecurityEvent();
            e.id = "e" + i; e.node = "node-a"; e.category = "cve"; e.severity = "critical";
            e.message = "CVE-2026-" + i; e.sourceLocation = "src"; e.timestamp = now - i;
            events.add(e);
        }
        SecurityEvent old = new SecurityEvent();
        old.id = "old"; old.node = "node-a"; old.severity = "warning";
        old.category = "ssh"; old.message = "old"; old.timestamp = now - 100_000_000L;
        events.add(old);
        SecurityEvent outside = new SecurityEvent();
        outside.id = "outside"; outside.node = "node-b"; outside.severity = "warning";
        outside.category = "ssh"; outside.message = "outside"; outside.timestamp = now;
        events.add(outside);
        store.ingest("node-a", events, null);

        ReportGenerator g = new ReportGenerator(registry(), null, store, tmp.resolve("reports"), () -> now);
        ReportData.SecuritySection sec = g.collectSecurity(
                ScopeSnapshot.limitedNodes(List.of("node-a")), now - 60_000L, now + 1_000L);
        assertEquals(20, sec.events.size());
        assertEquals(25, sec.criticalEvents, "窗口内全部事件都计入统计，截断只影响列表");
        assertEquals(25, sec.cveCount);
        assertTrue(sec.events.stream().noneMatch(e -> "outside".equals(e.id)));
        assertTrue(sec.events.stream().noneMatch(e -> "old".equals(e.id)));
    }

    @Test
    void collectLogsFullAndRestricted() {
        ReportLogs.LogCapability cap = new ReportLogs.LogCapability("local", false, false,
                List.of("本地后端按天分片"), new ReportLogs.ScanBudget(64L * 1024 * 1024, 200000),
                new ReportLogs.StorageStats(3, 4, "2026-10-01", "2026-10-08", 123456, false, ""));
        ReportGenerator g = new ReportGenerator(null, null, null, tmp.resolve("reports"));
        assertNull(g.collectLogs(allScope()), "未注入日志后端时章节不渲染");
        g.setLogs(() -> cap);

        ReportData.LogsSection full = g.collectLogs(allScope());
        assertNotNull(full);
        assertEquals("local", full.backend);
        assertEquals(64, full.scanBudgetMb);
        assertEquals(200000, full.scanBudgetLines);
        assertEquals(3, full.sources);
        assertEquals(4, full.nodes);
        assertEquals(123456, full.bytes);
        assertEquals("2026-10-08", full.newestDay);
        assertTrue(full.storageNote == null || full.storageNote.isEmpty());

        ReportData.LogsSection restricted = g.collectLogs(
                ScopeSnapshot.limitedNodes(List.of("web-01")));
        assertNotNull(restricted);
        assertEquals(0, restricted.sources);
        assertEquals(0, restricted.nodes);
        assertEquals(0, restricted.bytes);
        assertTrue(restricted.storageNote.contains("不展示"));
        assertEquals("local", restricted.backend);
    }

    @Test
    void collectAssetsPushesScopeAndAggregates() {
        FakeAssets fake = new FakeAssets();
        ReportGenerator g = new ReportGenerator(null, null, null, tmp.resolve("reports"));
        assertNull(g.collectAssets(allScope()), "未注入台账时章节不渲染");
        g.setAssets(fake);

        ReportData.AssetsSection sec = g.collectAssets(allScope());
        assertNotNull(sec);
        assertNull(fake.lastFilter.nodes(), "all 应折算出 null（不生效）");
        assertNull(fake.lastFilter.labels());
        assertEquals(12, sec.total);
        assertEquals(9, sec.changes);
        assertEquals(7, sec.changeWindowDays);
        assertEquals(5, sec.linksTotal);
        assertEquals(6, sec.noLinkAssets);
        assertEquals(1, sec.linkGroups.size());
        assertNotNull(sec.inspect);
        assertEquals(3, sec.inspect.findings);
        assertEquals(2, sec.inspect.byLevel.get("warning"));
        assertEquals(1, sec.inspect.byLevel.get("critical"));
        assertEquals(3, sec.inspect.sampled);

        ScopeSnapshot limited = new ScopeSnapshot();
        limited.nodeMode = ScopeSnapshot.MODE_LIMITED;
        limited.nodes = List.of("web-01");
        limited.assetMode = ScopeSnapshot.MODE_LIMITED;
        limited.labels = List.of(new ScopeLabel("biz", "pay"));
        g.collectAssets(limited);
        assertEquals(List.of("web-01"), fake.lastFilter.nodes());
        assertEquals(1, fake.lastFilter.labels().size());
        assertEquals("pay", fake.lastFilter.labels().get(0).value());
        assertEquals(List.of("web-01"), fake.lastScope.nodes());
        assertEquals(1, fake.lastScope.labels().size());
        assertEquals(List.of("web-01"), fake.lastNodes);

        ScopeSnapshot limitedEmpty = new ScopeSnapshot();
        limitedEmpty.nodeMode = ScopeSnapshot.MODE_LIMITED;
        limitedEmpty.nodes = List.of();
        g.collectAssets(limitedEmpty);
        assertNotNull(fake.lastFilter.nodes(), "受限且空必须下推非 null 空列表");
        assertTrue(fake.lastFilter.nodes().isEmpty());
    }

    @Test
    void collectContainerWithoutStoreOrClustersReturnsNull() {
        ReportGenerator g = new ReportGenerator(null, null, null, tmp.resolve("reports"));
        assertNull(g.collectContainer(allScope()));
        g.setMetrics(metrics(Map.of(), Map.of()));
        assertNull(g.collectContainer(allScope()), "没有集群时不产出空章节");
    }

    @Test
    void collectContainerAggregatesClustersMetricsAndFallbackAbnormal() {
        Map<String, List<Series>> latest = new HashMap<>();
        latest.put("k8s_cluster_up", List.of(
                series(Map.of("node", "vm-1", "instance", "k3s-dev", "name", "dev", "version", "v1.30"), 1),
                series(Map.of("node", "vm-2", "instance", "k3s-x", "name", "x"), 0)));
        latest.put("k8s_nodes_total", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 3)));
        latest.put("k8s_nodes_ready", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 2)));
        latest.put("k8s_pods_total", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 10)));
        latest.put("k8s_pods_running", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 7)));
        latest.put("k8s_pods_pending", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 2)));
        latest.put("k8s_pods_failed", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 1)));
        latest.put("k8s_deployments_total", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 4)));
        latest.put("k8s_deployments_unhealthy", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 1)));
        // vm-2 没有 k8s_pods_abnormal：异常 Pod 应退回 pending+failed
        latest.put("k8s_pods_pending", List.of(
                series(Map.of("node", "vm-1", "instance", "k3s-dev"), 2),
                series(Map.of("node", "vm-2", "instance", "k3s-x"), 1)));
        latest.put("k8s_pods_failed", List.of(
                series(Map.of("node", "vm-1", "instance", "k3s-dev"), 1),
                series(Map.of("node", "vm-2", "instance", "k3s-x"), 1)));

        ReportGenerator g = new ReportGenerator(null, metrics(latest, Map.of()), null, tmp.resolve("reports"));
        ReportData.ContainerSection sec = g.collectContainer(allScope());
        assertNotNull(sec);
        assertEquals(2, sec.clustersTotal);
        assertEquals(1, sec.clustersUp);
        assertEquals(3, sec.nodesTotal);
        assertEquals(2, sec.nodesReady);
        assertEquals(10, sec.podsTotal);
        assertEquals(7, sec.podsRunning);
        assertEquals(3, sec.podsPending);
        assertEquals(2, sec.podsFailed);
        // 两个集群都没有 k8s_pods_abnormal：异常 Pod 都退回 pending+failed（3 + 2 = 5）
        assertEquals(5, sec.podsAbnormal, "无 abnormal 指标时退回 pending+failed");
        assertEquals(1, sec.workloads.size());
        assertEquals("Deployment", sec.workloads.get(0).kind);
        assertEquals(1, sec.workloads.get(0).unhealthy);
        assertTrue(sec.snapshotNote.contains("当前快照"));

        ReportData.ContainerSection narrowed = g.collectContainer(
                ScopeSnapshot.limitedNodes(List.of("vm-2")));
        assertNotNull(narrowed);
        assertEquals(1, narrowed.clustersTotal);
        assertEquals(0, narrowed.clustersUp);
        assertEquals(0, narrowed.nodesTotal);
    }

    @Test
    void middlewareUsesUnifiedK8sKeyAndGeneratesFindings() {
        Map<String, List<Series>> latest = new HashMap<>();
        latest.put("k8s_cluster_up", List.of(
                series(Map.of("node", "vm-1", "instance", "k3s-dev", "name", "dev"), 1)));
        latest.put("k8s_nodes_total", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 3)));
        latest.put("k8s_nodes_ready", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 2)));
        latest.put("k8s_pods_failed", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 1)));
        latest.put("k8s_pods_pending", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 2)));
        latest.put("k8s_deployments_unhealthy", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 1)));
        latest.put("k8s_pods_running", List.of(series(Map.of("node", "vm-1", "instance", "k3s-dev"), 7)));
        latest.put("docker_containers_total", List.of(series(Map.of("node", "vm-1", "instance", "dock"), 0)));
        latest.put("docker_containers_running", List.of(series(Map.of("node", "vm-1", "instance", "dock"), 0)));
        latest.put("docker_containers_stopped", List.of(series(Map.of("node", "vm-1", "instance", "dock"), 2)));
        latest.put("docker_images_total", List.of(series(Map.of("node", "vm-1", "instance", "dock"), 5)));

        ReportGenerator g = new ReportGenerator(null, metrics(latest, Map.of()), null, tmp.resolve("reports"));
        ReportData data = g.collectData(new GenerateOptions("daily", List.of(ReportSections.MIDDLEWARE),
                allScope(), Map.of(), "tester"), 0, 1_000_000L, "daily");

        ReportData.MwInstance k8s = data.middleware.stream()
                .filter(m -> "k8s".equals(m.type)).findFirst().orElse(null);
        assertNotNull(k8s, "k8s 类型键应统一为 k8s");
        assertEquals(2, k8s.connUsed);
        assertEquals(3, k8s.connMax);
        assertTrue(k8s.extra.contains("未就绪节点 1"));
        assertTrue(k8s.extra.contains("失败 Pod 1"));
        assertTrue(k8s.extra.contains("异常 Deployment 1"));

        ReportData.MwInstance docker = data.middleware.stream()
                .filter(m -> "docker".equals(m.type)).findFirst().orElse(null);
        assertNotNull(docker);
        assertTrue(docker.up, "docker 以指标存在判活，0 容器不算离线");
        assertTrue(docker.extra.contains("已停止容器 2"));

        assertTrue(data.findings.stream().anyMatch(f -> "k8s/k3s-dev".equals(f.resource)
                && f.title.contains("未就绪节点")));
        assertTrue(data.findings.stream().anyMatch(f -> "docker/dock".equals(f.resource)
                && "info".equals(f.severity) && f.title.contains("已停止容器")));
    }

    @Test
    void collectDataFiltersScopeAndRecordsSkipped() {
        Node online = node("web-01", "g1", "online", 1_700_000_000_000L);
        Node offline = node("web-02", "g2", "offline", 1_699_999_000_000L);
        Map<String, List<Series>> ranges = new HashMap<>();
        ranges.put("web-01|cpu_usage", List.of(series(Map.of(), 40, 80)));
        ranges.put("web-01|mem_used_percent", List.of(series(Map.of(), 50, 85)));
        ranges.put("web-01|disk_used_percent", List.of(series(Map.of(), 60, 91)));
        ranges.put("web-01|load1", List.of(series(Map.of(), 5)));

        ReportGenerator g = new ReportGenerator(registry(online, offline),
                metrics(Map.of(), ranges), null, tmp.resolve("reports"), () -> 1_700_000_000_000L);
        GenerateOptions opts = new GenerateOptions("daily", null,
                ScopeSnapshot.limitedNodes(List.of("web-01")),
                Map.of(ReportSections.LOGS, "缺少 logs:read 权限"), "alice");
        ReportData data = g.collectData(opts, 0, 1_700_000_000_000L, "daily");
        assertEquals(1, data.nodes.size());
        assertEquals("web-01", data.nodes.get(0).name);
        assertEquals(1, data.summary.total);
        assertEquals(1, data.summary.online);
        assertEquals(0, data.summary.offline);
        assertEquals("指定 1 个节点（1 台在范围内）", data.scope.desc);
        assertEquals("alice", data.scope.actor);
        assertEquals(1, data.skipped.size());
        assertEquals(ReportSections.LOGS, data.skipped.get(0).id);
        assertTrue(data.scope.sections.contains(ReportSections.HOSTS));
        assertFalse(data.scope.sections.contains(ReportSections.LOGS));
        assertNotNull(data.conclusion);
        assertEquals("预警", data.conclusion.rating);
        assertEquals("critical", data.conclusion.ratingClass);
        assertTrue(data.findings.stream().anyMatch(f -> "磁盘使用率偏高".equals(f.title)));
    }

    @Test
    void generateHistoryDownloadDeleteAndPathSafety() throws Exception {
        ReportGenerator g = new ReportGenerator(null, null, null, tmp.resolve("reports"),
                () -> 1_754_179_200_000L);
        String id = g.generate("daily");
        assertTrue(id.startsWith("daily-"));
        assertTrue(Files.exists(tmp.resolve("reports").resolve(id + ".html")));
        String html = g.getHtml(id);
        assertTrue(html.contains("系统巡检报告"));
        List<ReportData.ReportMeta> hist = g.history();
        assertEquals(1, hist.size());
        assertEquals(id, hist.get(0).id);
        assertEquals("daily", hist.get(0).type);
        assertTrue(hist.get(0).period.contains("~"));
        assertTrue(hist.get(0).scope.contains("全部节点"));

        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> g.delete("../escape"));
        assertTrue(bad.getMessage().contains("非法报告 ID"));
        g.delete(id);
        assertFalse(Files.exists(tmp.resolve("reports").resolve(id + ".html")));
        assertTrue(g.history().isEmpty());
        assertThrows(RuntimeException.class, () -> g.getHtml(id));
    }

    @Test
    void historyPersistsAcrossRestart() {
        Path dir = tmp.resolve("reports");
        ReportGenerator g = new ReportGenerator(null, null, null, dir, () -> 1_754_179_200_000L);
        String id = g.generate("weekly");
        ReportGenerator again = new ReportGenerator(null, null, null, dir);
        assertEquals(1, again.history().size());
        assertEquals(id, again.history().get(0).id);
    }

    @Test
    void statsCountsHtmlFilesAndBytes() throws Exception {
        Path dir = tmp.resolve("reports");
        ReportGenerator g = new ReportGenerator(null, null, null, dir, () -> 1_754_179_200_000L);
        String id = g.generate("daily");
        Files.writeString(dir.resolve("extra.html"), "<html>extra</html>");
        Files.writeString(dir.resolve("history.json"), "[]");

        ReportGenerator.Stats stats = g.stats();

        assertEquals(2, stats.files());
        assertEquals(Files.size(dir.resolve(id + ".html")) + Files.size(dir.resolve("extra.html")),
                stats.bytes());
    }

    @Test
    void pruneBeforeDeletesOldFilesAndHistoryEntries() throws Exception {
        long old = 1_700_000_000_000L;
        long recent = 1_800_000_000_000L;
        long cutoff = 1_750_000_000_000L;
        AtomicLong clock = new AtomicLong(old);
        Path dir = tmp.resolve("reports");
        ReportGenerator g = new ReportGenerator(null, null, null, dir, clock::get);
        String oldId = g.generate("daily");
        Path oldFile = dir.resolve(oldId + ".html");
        long oldBytes = Files.size(oldFile);
        Files.setLastModifiedTime(oldFile, FileTime.fromMillis(old));
        clock.set(recent);
        String newId = g.generate("daily");
        Files.setLastModifiedTime(dir.resolve(newId + ".html"), FileTime.fromMillis(recent));

        ReportGenerator.PruneResult pruned = g.pruneBefore(cutoff);

        assertEquals(1, pruned.files());
        assertEquals(1, pruned.history());
        assertEquals(oldBytes, pruned.bytes());
        assertFalse(Files.exists(oldFile));
        assertTrue(Files.exists(dir.resolve(newId + ".html")));
        assertEquals(1, g.history().size());
        assertEquals(newId, g.history().get(0).id);
        ReportGenerator reloaded = new ReportGenerator(null, null, null, dir);
        assertEquals(1, reloaded.history().size());
        assertEquals(newId, reloaded.history().get(0).id);
    }

    private static class FakeAssets implements ReportAssets {
        AssetFilter lastFilter;
        AssetFilter lastScope;
        List<String> lastNodes;
        int count;

        @Override
        public AssetStats stats(AssetFilter filter, long changesSince) {
            lastFilter = filter;
            return new AssetStats(12, 1, 3, 2, 4, 9);
        }

        @Override
        public LinkOverview linkOverview(AssetFilter scope) {
            lastScope = scope;
            return new LinkOverview(5, 6, List.of(new LinkGroup("host", "runs_on", "middleware-instance", "discovery", 5)));
        }

        @Override
        public List<InspectRun> inspectRunsInNodes(int limit, List<String> nodes) {
            lastNodes = nodes;
            return List.of(new InspectRun(7, 1_700_000_000_000L, "schedule", 12, 1, 3, false));
        }

        @Override
        public FindingsResult inspectFindingsInNodes(long runId, int limit, List<String> nodes) {
            return new FindingsResult(List.of(
                    new InspectFinding("critical"),
                    new InspectFinding("warning"),
                    new InspectFinding("warning")), true);
        }

        @Override
        public int count(AssetFilter filter) {
            count++;
            return 3;
        }
    }
}
