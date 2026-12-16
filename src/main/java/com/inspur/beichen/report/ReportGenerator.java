package com.inspur.beichen.report;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.inspect.ScopeLabel;
import com.inspur.beichen.inspect.ScopeSnapshot;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.security.SecurityBaseline;
import com.inspur.beichen.security.SecurityEvent;
import com.inspur.beichen.security.SecurityStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/** 巡检报告生成器：采集数据、渲染 HTML、持久化历史（与英招 Go 版 report.go 对齐）。 */
public class ReportGenerator {

    /** 趋势查询步长（1 小时）。 */
    private static final long ONE_HOUR_MS = 3_600_000L;
    /** 资产变更统计窗口天数。 */
    private static final int ASSET_CHANGE_WINDOW_DAYS = 7;
    /** 报告周期展示格式。 */
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    /** 报告 ID 时间戳格式。 */
    private static final DateTimeFormatter ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 历史索引 JSON 序列化器（忽略未知字段，兼容旧版本文件）。 */
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 主机 CPU 使用率告警/严重阈值（%）。 */
    private static final double CPU_WARN = 70.0, CPU_CRIT = 85.0;
    /** 主机内存使用率告警/严重阈值（%）。 */
    private static final double MEM_WARN = 80.0, MEM_CRIT = 90.0;
    /** 主机磁盘使用率告警/严重阈值（%）。 */
    private static final double DISK_WARN = 80.0, DISK_CRIT = 90.0;
    /** 中间件连接数使用率告警/严重阈值（%）。 */
    private static final double CONN_WARN = 80.0, CONN_CRIT = 90.0;
    /** 缓存命中率告警/严重阈值（%，低于即告警，故严重阈值更低）。 */
    private static final double HIT_WARN = 90.0, HIT_CRIT = 80.0;
    /** Redis 内存使用率告警/严重阈值（%）。 */
    private static final double REDIS_MEM_WARN = 80.0, REDIS_MEM_CRIT = 90.0;
    /** Redis 命令延迟告警/严重阈值（ms）。 */
    private static final double REDIS_LAT_WARN = 5.0, REDIS_LAT_CRIT = 20.0;
    /** 数据库语句响应时间告警/严重阈值（ms）。 */
    private static final double DB_LAT_WARN = 50.0, DB_LAT_CRIT = 200.0;

    /** 节点注册表。 */
    private NodeRegistry nodeMgr;
    /** 指标查询能力。 */
    private ReportMetrics metrics;
    /** 安全中心存储。 */
    private final SecurityStore secStore;
    /** 报告文件存放目录。 */
    private final Path dir;
    /** 时钟源。 */
    private final LongSupplier clock;
    /** 资产台账聚合能力（可选）。 */
    private ReportAssets assets;
    /** 日志能力查询（可选）。 */
    private ReportLogs logs;

    /** 保护历史记录列表与落盘的锁。 */
    private final Object historyLock = new Object();
    /** 历史报告元数据列表（按生成顺序）。 */
    private List<ReportData.ReportMeta> history = new ArrayList<>();

    /** 使用系统时钟构造生成器。 */
    public ReportGenerator(NodeRegistry nodeMgr, ReportMetrics metrics, SecurityStore secStore, Path dir) {
        this(nodeMgr, metrics, secStore, dir, System::currentTimeMillis);
    }

    /**
     * 构造生成器并加载历史索引。
     *
     * @param nodeMgr  节点注册表
     * @param metrics  指标查询能力
     * @param secStore 安全中心存储
     * @param dir      报告目录，null 时使用 reports
     * @param clock    时钟源，null 时使用系统时钟
     */
    public ReportGenerator(NodeRegistry nodeMgr, ReportMetrics metrics, SecurityStore secStore,
                           Path dir, LongSupplier clock) {
        this.nodeMgr = nodeMgr;
        this.metrics = metrics;
        this.secStore = secStore;
        this.dir = dir == null ? Path.of("reports") : dir;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        try {
            Files.createDirectories(this.dir);
        } catch (IOException ignored) {
            // 目录不可创建时在生成阶段报错，不阻断构造
        }
        this.history = loadHistory();
    }

    /** 注入节点注册表。 */
    public void setNodeRegistry(NodeRegistry nodeMgr) {
        this.nodeMgr = nodeMgr;
    }

    /** 注入指标查询能力。 */
    public void setMetrics(ReportMetrics metrics) {
        this.metrics = metrics;
    }

    /** 注入资产台账聚合能力。 */
    public void setAssets(ReportAssets assets) {
        this.assets = assets;
    }

    /** 注入日志能力查询。 */
    public void setLogs(ReportLogs logs) {
        this.logs = logs;
    }

    // ---- 范围与口径 ----

    /** 判断节点是否落在范围快照内；null 或非受限模式视为全部覆盖。 */
    public static boolean scopeCovers(ScopeSnapshot s, String node) {
        if (s == null) {
            return true;
        }
        if (!ScopeSnapshot.MODE_LIMITED.equals(s.nodeMode)) {
            return true;
        }
        if (s.nodes == null || node == null) {
            return false;
        }
        return s.nodes.contains(node);
    }

    /** 生成范围中文描述（全部节点 / 指定 N 个节点）。 */
    public static String scopeDesc(ScopeSnapshot s, int nodeCount) {
        if (s == null || !ScopeSnapshot.MODE_LIMITED.equals(s.nodeMode)) {
            return String.format(Locale.ROOT, "全部节点（%d 台）", nodeCount);
        }
        int declared = s.nodes == null ? 0 : s.nodes.size();
        return String.format(Locale.ROOT, "指定 %d 个节点（%d 台在范围内）", declared, nodeCount);
    }

    // ---- 生成与历史 ----

    /** 以指定类型生成全量报告（不限范围、全选章节）。 */
    public String generate(String type) {
        return generateWith(new GenerateOptions(type, null, null, null, null));
    }

    /**
     * 按选项生成报告：采集数据、渲染 HTML、写入文件并更新历史索引。
     *
     * @param opts 生成选项，null 时使用默认选项
     * @return 生成的报告 ID
     */
    public String generateWith(GenerateOptions opts) {
        if (opts == null) {
            opts = new GenerateOptions();
        }
        String rt = opts.type == null || opts.type.isBlank() ? "daily" : opts.type;
        long nowMs = clock.getAsLong();
        ZonedDateTime now = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault());
        ZonedDateTime start;
        switch (rt) {
            case "weekly" -> start = now.minusDays(7);
            case "monthly" -> start = now.minusMonths(1);
            default -> start = now.minusDays(1);
        }
        ReportData data = collectData(opts, start.toInstant().toEpochMilli(), now.toInstant().toEpochMilli(), rt);
        String html = ReportRenderer.render(data);
        String id = rt + "-" + ID_FMT.format(now);
        Path path = dir.resolve(id + ".html");
        try {
            Files.createDirectories(dir);
            Files.writeString(path, html, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("写入报告文件失败: " + e.getMessage(), e);
        }
        ReportData.ReportMeta meta = new ReportData.ReportMeta();
        meta.id = id;
        meta.type = rt;
        meta.period = data.period;
        meta.generatedAt = data.generatedAt;
        meta.path = path.toString();
        meta.scope = data.scope == null ? "" : data.scope.desc;
        meta.sections = data.scope == null || data.scope.sections == null
                ? new ArrayList<>() : new ArrayList<>(data.scope.sections);
        List<String> skipped = new ArrayList<>();
        if (data.skipped != null) {
            for (ReportData.SkippedSection s : data.skipped) {
                skipped.add(s.title);
            }
        }
        meta.skipped = skipped.isEmpty() ? null : skipped;
        synchronized (historyLock) {
            history.add(meta);
            if (history.size() > 50) {
                history = new ArrayList<>(history.subList(history.size() - 50, history.size()));
            }
            persistHistoryLocked();
        }
        return id;
    }

    /** 读取指定报告 ID 的 HTML 内容；不存在时抛出 IllegalStateException。 */
    public String getHtml(String id) {
        Path path = dir.resolve(id + ".html");
        if (!Files.exists(path)) {
            throw new IllegalStateException("report not found");
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("report not found", e);
        }
    }

    /** 返回历史报告元数据副本，按生成时间倒序（最新在前）。 */
    public List<ReportData.ReportMeta> history() {
        synchronized (historyLock) {
            List<ReportData.ReportMeta> out = new ArrayList<>(history);
            java.util.Collections.reverse(out);
            return out;
        }
    }

    /** 报告目录占用统计。 */
    public record Stats(int files, long bytes) {
    }

    /** 一次报告清理的结果。 */
    public record PruneResult(int files, int history, long bytes) {
    }

    /** 统计报告目录中 HTML 文件的数量与总占用字节数。 */
    public Stats stats() {
        int files = 0;
        long bytes = 0;
        try {
            if (!Files.isDirectory(dir)) {
                return new Stats(0, 0);
            }
            try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
                for (Path p : (Iterable<Path>) entries::iterator) {
                    if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".html")) {
                        continue;
                    }
                    files++;
                    try {
                        bytes += Files.size(p);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
            return new Stats(0, 0);
        }
        return new Stats(files, bytes);
    }

    /**
     * 删除修改时间早于 cutoff 的报告 HTML 文件，并同步裁剪历史索引中生成时间早于 cutoff 的条目。
     * 文件与历史必须一起处理，避免出现「历史有记录但点开 404」或「文件永久滞留磁盘」。
     */
    public PruneResult pruneBefore(long cutoffMs) {
        int files = 0;
        long bytes = 0;
        try {
            if (Files.isDirectory(dir)) {
                try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
                    for (Path p : (Iterable<Path>) entries::iterator) {
                        if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".html")) {
                            continue;
                        }
                        try {
                            long mtime = Files.getLastModifiedTime(p).toMillis();
                            if (mtime >= cutoffMs) {
                                continue;
                            }
                            long size = Files.size(p);
                            Files.deleteIfExists(p);
                            files++;
                            bytes += size;
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        }
        int removedHistory = 0;
        synchronized (historyLock) {
            List<ReportData.ReportMeta> kept = new ArrayList<>();
            for (ReportData.ReportMeta m : history) {
                if (m.generatedAt > 0 && m.generatedAt < cutoffMs) {
                    removedHistory++;
                    continue;
                }
                kept.add(m);
            }
            if (removedHistory > 0) {
                history = kept;
                persistHistoryLocked();
            }
        }
        return new PruneResult(files, removedHistory, bytes);
    }

    /** 删除报告文件及历史索引条目；非法 ID 抛出 IllegalArgumentException。 */
    public void delete(String id) {
        if (id == null || id.isEmpty() || id.contains("/") || id.contains("\\") || id.contains("..")) {
            throw new IllegalArgumentException("非法报告 ID: \"" + id + "\"");
        }
        Path path = dir.resolve(id + ".html");
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new IllegalStateException("删除报告文件失败: " + e.getMessage(), e);
        }
        synchronized (historyLock) {
            List<ReportData.ReportMeta> kept = new ArrayList<>();
            boolean found = false;
            for (ReportData.ReportMeta m : history) {
                if (id.equals(m.id)) {
                    found = true;
                    continue;
                }
                kept.add(m);
            }
            if (found) {
                history = kept;
                persistHistoryLocked();
            }
        }
    }

    /** 历史索引文件路径。 */
    private Path historyPath() {
        return dir.resolve("history.json");
    }

    /** 加载历史索引文件；不存在或解析失败返回空列表。 */
    private List<ReportData.ReportMeta> loadHistory() {
        Path p = historyPath();
        if (!Files.exists(p)) {
            return new ArrayList<>();
        }
        try {
            byte[] b = Files.readAllBytes(p);
            ReportData.ReportMeta[] arr = JSON.readValue(b, ReportData.ReportMeta[].class);
            List<ReportData.ReportMeta> out = new ArrayList<>();
            if (arr != null) {
                for (ReportData.ReportMeta m : arr) {
                    if (m != null) out.add(m);
                }
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 将历史索引写盘（调用方须持有 historyLock）；失败静默忽略。 */
    private void persistHistoryLocked() {
        try {
            Files.createDirectories(dir);
            byte[] b = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(history);
            Files.write(historyPath(), b);
        } catch (Exception ignored) {
            // 历史落盘失败不阻断报告生成（与 Go 版一致）
        }
    }

    // ---- 数据收集 ----

    /**
     * 按范围与章节选项采集报告数据（不渲染、不落盘）。
     *
     * @param opts    生成选项
     * @param startMs 统计窗口开始时间
     * @param endMs   统计窗口结束时间
     * @param period  报告周期类型
     * @return 完整报告数据模型
     */
    public ReportData collectData(GenerateOptions opts, long startMs, long endMs, String period) {
        if (opts == null) {
            opts = new GenerateOptions();
        }
        final GenerateOptions effectiveOpts = opts;
        ScopeSnapshot scope = opts.scope;
        Map<String, String> skippedMap = opts.skipped == null ? Map.of() : opts.skipped;
        java.util.function.Predicate<String> want = id ->
                effectiveOpts.selected(id) && !skippedMap.containsKey(id);

        List<Node> all = nodeMgr == null ? List.of() : nodeMgr.listHostNodes();
        List<Node> nodes = new ArrayList<>();
        for (Node n : all) {
            if (scopeCovers(scope, n.hostname)) {
                nodes.add(n);
            }
        }
        int online = 0, offline = 0;
        for (Node n : nodes) {
            if ("online".equals(n.status)) online++;
            else offline++;
        }

        List<ReportData.NodeStat> nodeStats = new ArrayList<>();
        List<ReportData.HostTrend> trends = new ArrayList<>();
        double sumCpuAvg = 0, sumMemAvg = 0, sumDiskAvg = 0;
        double sumCpuMax = 0, sumMemMax = 0, sumDiskMax = 0;

        for (Node n : nodes) {
            ReportData.NodeStat ns = new ReportData.NodeStat();
            ns.name = n.hostname == null ? "" : n.hostname;
            ns.ip = n.ip == null ? "" : n.ip;
            ns.os = n.os == null ? "" : n.os;
            ns.group = n.group == null ? "" : n.group;
            ns.status = n.status == null ? "" : n.status;
            ns.lastSeen = n.lastSeen;
            List<ReportData.LinePoint> cpuPts = new ArrayList<>();
            List<ReportData.LinePoint> memPts = new ArrayList<>();
            List<ReportData.LinePoint> diskPts = new ArrayList<>();

            List<Series> cpuS = queryRange(n.hostname, "cpu_usage", startMs, endMs, ONE_HOUR_MS);
            if (!cpuS.isEmpty()) {
                double[] am = avgMax(cpuS);
                ns.cpuAvg = am[0];
                ns.cpuMax = am[1];
                cpuPts = ReportMetrics.toPoints(cpuS);
            }
            List<Series> memS = queryRange(n.hostname, "mem_used_percent", startMs, endMs, ONE_HOUR_MS);
            if (!memS.isEmpty()) {
                double[] am = avgMax(memS);
                ns.memAvg = am[0];
                ns.memMax = am[1];
                memPts = ReportMetrics.toPoints(memS);
            }
            List<Series> diskS = queryRange(n.hostname, "disk_used_percent", startMs, endMs, ONE_HOUR_MS);
            if (!diskS.isEmpty()) {
                double[] am = avgMax(diskS);
                ns.diskAvg = am[0];
                ns.diskMax = am[1];
                diskPts = ReportMetrics.toPoints(diskS);
            }
            List<Series> loadS = queryRange(n.hostname, "load1", startMs, endMs, ONE_HOUR_MS);
            if (!loadS.isEmpty()) {
                Double v = lastValue(loadS);
                if (v != null) {
                    ns.loadAvg = v;
                }
            }
            ns.netIfaces = collectNetwork(n.hostname);
            ns.diskIO = collectDiskIO(n.hostname);
            ns.partitions = collectPartitions(n.hostname);
            ReportPayload pl = nodeMgr == null ? null : nodeMgr.lastPayload(n.hostname);
            if (pl != null && pl.processes != null) {
                List<ReportData.ProcStat> procs = new ArrayList<>();
                for (com.inspur.beichen.ingest.ProcessStat p : pl.processes) {
                    if (p == null) continue;
                    procs.add(new ReportData.ProcStat(p.pid, p.name == null ? "" : p.name, p.cpu, p.mem));
                }
                procs.sort((a, b) -> Double.compare(b.cpuPct, a.cpuPct));
                if (procs.size() > 10) {
                    procs = new ArrayList<>(procs.subList(0, 10));
                }
                ns.processes = procs;
            }
            evalHostHealth(ns);
            nodeStats.add(ns);
            if ("online".equals(n.status)) {
                sumCpuAvg += ns.cpuAvg;
                sumMemAvg += ns.memAvg;
                sumDiskAvg += ns.diskAvg;
                sumCpuMax += ns.cpuMax;
                sumMemMax += ns.memMax;
                sumDiskMax += ns.diskMax;
            }
            trends.add(new ReportData.HostTrend(ns.name, cpuPts, memPts, diskPts));
        }

        int onlineN = online == 0 ? 1 : online;
        ReportData.Summary summary = new ReportData.Summary();
        summary.total = nodes.size();
        summary.online = online;
        summary.offline = offline;
        summary.cpuAvg = round1(sumCpuAvg / onlineN);
        summary.cpuMax = round1(sumCpuMax / onlineN);
        summary.memAvg = round1(sumMemAvg / onlineN);
        summary.memMax = round1(sumMemMax / onlineN);
        summary.diskAvg = round1(sumDiskAvg / onlineN);
        summary.diskMax = round1(sumDiskMax / onlineN);

        List<ReportData.MwInstance> mw = new ArrayList<>();
        if (want.test(ReportSections.MIDDLEWARE)) {
            mw = collectMiddleware(scope, startMs, endMs, ONE_HOUR_MS);
        }
        List<ReportData.ChartItem> charts = new ArrayList<>();
        if (want.test(ReportSections.HOSTS)) {
            charts = ReportCharts.buildCharts(nodeStats, trends);
        }
        ReportData.SecuritySection sec = null;
        if (want.test(ReportSections.SECURITY)) {
            sec = collectSecurity(scope, startMs, endMs);
        }
        ReportData.AssetsSection assetsSec = null;
        if (want.test(ReportSections.ASSETS)) {
            assetsSec = collectAssets(scope);
        }
        ReportData.ContainerSection containerSec = null;
        if (want.test(ReportSections.CONTAINER)) {
            containerSec = collectContainer(scope);
        }
        ReportData.LogsSection logsSec = null;
        if (want.test(ReportSections.LOGS)) {
            logsSec = collectLogs(scope);
        }

        List<ReportData.Finding> findings = buildFindings(nodeStats, mw);
        findings.addAll(buildSecurityFindings(sec));
        Map<String, Integer> sevOrder = Map.of("critical", 0, "warning", 1, "info", 2);
        findings.sort(Comparator.comparingInt(f -> sevOrder.getOrDefault(f.severity, 3)));

        ReportData.Conclusion conclusion = buildConclusion(nodeStats, findings);
        ReportData.Comparison comparison = buildComparison(startMs, endMs, nodeStats, summary);

        List<String> sections = new ArrayList<>();
        for (String id : ReportSections.ALL) {
            if (want.test(id)) {
                sections.add(id);
            }
        }
        List<ReportData.SkippedSection> skipped = new ArrayList<>();
        for (Map.Entry<String, String> e : skippedMap.entrySet()) {
            if (opts.selected(e.getKey())) {
                skipped.add(new ReportData.SkippedSection(e.getKey(),
                        ReportSections.title(e.getKey()), e.getValue()));
            }
        }
        skipped.sort(Comparator.comparing(s -> s.id));

        ReportData data = new ReportData();
        data.period = PERIOD_FMT.format(Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault()))
                + " ~ " + PERIOD_FMT.format(Instant.ofEpochMilli(endMs).atZone(ZoneId.systemDefault()));
        data.generatedAt = clock.getAsLong();
        data.summary = summary;
        data.charts = charts;
        data.nodes = nodeStats;
        data.middleware = mw;
        data.findings = findings;
        data.conclusion = conclusion;
        data.comparison = comparison;
        data.security = sec;
        data.assets = assetsSec;
        data.container = containerSec;
        data.logs = logsSec;
        data.scope = new ReportData.ScopeInfo();
        data.scope.actor = opts.actor == null ? "" : opts.actor;
        data.scope.desc = scopeDesc(scope, nodes.size());
        data.scope.nodes = nodes.size();
        data.scope.sections = sections;
        data.skipped = skipped;
        return data;
    }

    /** 范围查询封装：指标能力缺失或查询异常时返回空列表。 */
    private List<Series> queryRange(String node, String metric, long startMs, long endMs, long stepMs) {
        if (metrics == null) {
            return List.of();
        }
        try {
            List<Series> s = metrics.queryRange(node, metric, Map.of(), startMs, endMs, stepMs);
            return s == null ? List.of() : s;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 即时查询封装：指标能力缺失或查询异常时返回空列表。 */
    private List<Series> queryAllLatest(String metric, Map<String, String> labels) {
        if (metrics == null) {
            return List.of();
        }
        try {
            List<Series> s = metrics.queryAllLatest(metric, labels);
            return s == null ? List.of() : s;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    // ---- 主机深化指标 ----

    /** 采集节点各网卡的最新收发速率与丢包率，按总速率倒序。 */
    private List<ReportData.NetIfaceStat> collectNetwork(String node) {
        Map<String, String> nodeLabel = Map.of("node", node);
        List<Series> recv = queryAllLatest("network_recv_rate", nodeLabel);
        List<Series> sent = queryAllLatest("network_sent_rate", nodeLabel);
        List<Series> drop = queryAllLatest("network_drop_rate", nodeLabel);
        Map<String, ReportData.NetIfaceStat> byIface = new LinkedHashMap<>();
        java.util.function.Function<String, ReportData.NetIfaceStat> get = iface -> {
            String name = iface == null || iface.isEmpty() ? "eth0" : iface;
            return byIface.computeIfAbsent(name, k -> {
                ReportData.NetIfaceStat st = new ReportData.NetIfaceStat();
                st.name = k;
                return st;
            });
        };
        for (Series s : recv) {
            String iface = labelOr(s, "iface", labelOr(s, "device", ""));
            ReportData.NetIfaceStat st = get.apply(iface);
            if (hasPoints(s)) st.recvMBps = ReportMetrics.lastValue(s) / 1e6;
        }
        for (Series s : sent) {
            String iface = labelOr(s, "iface", labelOr(s, "device", ""));
            ReportData.NetIfaceStat st = get.apply(iface);
            if (hasPoints(s)) st.sentMBps = ReportMetrics.lastValue(s) / 1e6;
        }
        for (Series s : drop) {
            String iface = labelOr(s, "iface", labelOr(s, "device", ""));
            ReportData.NetIfaceStat st = get.apply(iface);
            if (hasPoints(s)) st.dropPps = ReportMetrics.lastValue(s);
        }
        List<ReportData.NetIfaceStat> out = new ArrayList<>(byIface.values());
        out.sort((a, b) -> Double.compare(b.recvMBps + b.sentMBps, a.recvMBps + a.sentMBps));
        return out;
    }

    /** 采集节点各磁盘设备的最新读写速率与 IOPS，按总速率倒序。 */
    private List<ReportData.DiskIOStat> collectDiskIO(String node) {
        Map<String, String> nodeLabel = Map.of("node", node);
        List<Series> read = queryAllLatest("disk_read_rate", nodeLabel);
        List<Series> write = queryAllLatest("disk_write_rate", nodeLabel);
        List<Series> riops = queryAllLatest("disk_read_iops", nodeLabel);
        List<Series> wiops = queryAllLatest("disk_write_iops", nodeLabel);
        Map<String, ReportData.DiskIOStat> byDev = new LinkedHashMap<>();
        java.util.function.Function<String, ReportData.DiskIOStat> get = dev -> {
            String name = dev == null || dev.isEmpty() ? "sda" : dev;
            return byDev.computeIfAbsent(name, k -> {
                ReportData.DiskIOStat st = new ReportData.DiskIOStat();
                st.device = k;
                return st;
            });
        };
        for (Series s : read) {
            String dev = labelOr(s, "device", labelOr(s, "disk", ""));
            ReportData.DiskIOStat st = get.apply(dev);
            if (hasPoints(s)) st.readMBps = ReportMetrics.lastValue(s) / 1e6;
        }
        for (Series s : write) {
            String dev = labelOr(s, "device", labelOr(s, "disk", ""));
            ReportData.DiskIOStat st = get.apply(dev);
            if (hasPoints(s)) st.writeMBps = ReportMetrics.lastValue(s) / 1e6;
        }
        for (Series s : riops) {
            String dev = labelOr(s, "device", labelOr(s, "disk", ""));
            ReportData.DiskIOStat st = get.apply(dev);
            if (hasPoints(s)) st.readIOPS = ReportMetrics.lastValue(s);
        }
        for (Series s : wiops) {
            String dev = labelOr(s, "device", labelOr(s, "disk", ""));
            ReportData.DiskIOStat st = get.apply(dev);
            if (hasPoints(s)) st.writeIOPS = ReportMetrics.lastValue(s);
        }
        List<ReportData.DiskIOStat> out = new ArrayList<>(byDev.values());
        out.sort((a, b) -> Double.compare(b.readMBps + b.writeMBps, a.readMBps + a.writeMBps));
        return out;
    }

    /** 采集节点各分区使用率与容量，按使用率倒序，最多保留 8 个。 */
    private List<ReportData.DiskPartStat> collectPartitions(String node) {
        Map<String, String> nodeLabel = Map.of("node", node);
        List<Series> pct = queryAllLatest("disk_used_percent", nodeLabel);
        List<Series> used = queryAllLatest("disk_used", nodeLabel);
        List<Series> total = queryAllLatest("disk_total", nodeLabel);
        Map<String, ReportData.DiskPartStat> byMount = new LinkedHashMap<>();
        java.util.function.Function<String, ReportData.DiskPartStat> get = mount -> {
            String name = mount == null || mount.isEmpty() ? "/" : mount;
            return byMount.computeIfAbsent(name, k -> {
                ReportData.DiskPartStat st = new ReportData.DiskPartStat();
                st.mount = k;
                return st;
            });
        };
        for (Series s : pct) {
            String mount = labelOr(s, "mount", labelOr(s, "device", ""));
            ReportData.DiskPartStat st = get.apply(mount);
            st.device = labelOr(s, "device", "");
            st.fstype = labelOr(s, "fstype", "");
            if (hasPoints(s)) st.usedPct = ReportMetrics.lastValue(s);
        }
        for (Series s : used) {
            String mount = labelOr(s, "mount", labelOr(s, "device", ""));
            ReportData.DiskPartStat st = get.apply(mount);
            if (hasPoints(s)) st.usedGB = ReportMetrics.lastValue(s) / 1e9;
        }
        for (Series s : total) {
            String mount = labelOr(s, "mount", labelOr(s, "device", ""));
            ReportData.DiskPartStat st = get.apply(mount);
            if (hasPoints(s)) st.totalGB = ReportMetrics.lastValue(s) / 1e9;
        }
        List<ReportData.DiskPartStat> out = new ArrayList<>(byMount.values());
        out.sort((a, b) -> Double.compare(b.usedPct, a.usedPct));
        if (out.size() > 8) {
            out = new ArrayList<>(out.subList(0, 8));
        }
        return out;
    }

    // ---- 资产与配置 ----

    /** 采集资产与配置章节数据；资产能力缺失或统计失败返回 null。 */
    public ReportData.AssetsSection collectAssets(ScopeSnapshot scope) {
        if (assets == null) {
            return null;
        }
        long since = clock.getAsLong() - ASSET_CHANGE_WINDOW_DAYS * 24L * 3600 * 1000;
        List<String> nodes = scopeNodes(scope);
        List<ReportAssets.LabelSelector> labels = scopeLabels(scope);
        ReportAssets.AssetFilter filter = new ReportAssets.AssetFilter(null, nodes, labels, 0);
        ReportAssets.AssetStats stats;
        try {
            stats = assets.stats(filter, since);
        } catch (RuntimeException e) {
            return null;
        }
        if (stats == null) {
            return null;
        }
        ReportData.AssetsSection sec = new ReportData.AssetsSection();
        sec.total = stats.total();
        sec.missing = stats.missing();
        sec.noOwner = stats.noOwner();
        sec.conflict = stats.conflict();
        sec.ignored = stats.ignored();
        sec.changes = stats.changes();
        sec.changeWindowDays = ASSET_CHANGE_WINDOW_DAYS;
        try {
            ReportAssets.LinkOverview ov = assets.linkOverview(filter);
            if (ov != null) {
                sec.linksTotal = ov.totalLinks();
                sec.noLinkAssets = ov.assetsWithoutLinks();
                if (ov.groups() != null) {
                    for (ReportAssets.LinkGroup g : ov.groups()) {
                        sec.linkGroups.add(new ReportData.AssetLinkGroup(g.fromType(), g.kind(),
                                g.toType(), g.source(), g.count()));
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        try {
            List<ReportAssets.InspectRun> runs = assets.inspectRunsInNodes(1, nodes);
            if (runs != null && !runs.isEmpty()) {
                ReportAssets.InspectRun run = runs.get(0);
                ReportData.AssetInspectInfo info = new ReportData.AssetInspectInfo();
                info.at = run.startedAt();
                info.actor = run.actor() == null ? "" : run.actor();
                info.assets = run.assets();
                info.findings = run.findings();
                info.baselined = run.baselined();
                info.truncated = run.truncated();
                ReportAssets.FindingsResult fr = assets.inspectFindingsInNodes(run.id(), 500, nodes);
                if (fr != null && fr.findings() != null && !fr.findings().isEmpty()) {
                    Map<String, Integer> byLevel = new LinkedHashMap<>();
                    for (ReportAssets.InspectFinding fd : fr.findings()) {
                        String level = fd == null || fd.level() == null ? "" : fd.level();
                        byLevel.merge(level, 1, Integer::sum);
                    }
                    info.byLevel = byLevel;
                    info.sampled = fr.findings().size();
                }
                sec.inspect = info;
            }
        } catch (RuntimeException ignored) {
        }
        return sec;
    }

    /** 把范围快照的节点维度转换为过滤列表：非受限返回 null，受限且无节点返回空列表。 */
    private static List<String> scopeNodes(ScopeSnapshot scope) {
        if (scope == null || !ScopeSnapshot.MODE_LIMITED.equals(scope.nodeMode)) {
            return null;
        }
        return scope.nodes == null ? List.of() : new ArrayList<>(scope.nodes);
    }

    /** 把范围快照的业务标签维度转换为标签选择器列表：非受限返回 null。 */
    private static List<ReportAssets.LabelSelector> scopeLabels(ScopeSnapshot scope) {
        if (scope == null || !ScopeSnapshot.MODE_LIMITED.equals(scope.assetMode)) {
            return null;
        }
        List<ReportAssets.LabelSelector> out = new ArrayList<>();
        if (scope.labels != null) {
            for (ScopeLabel l : scope.labels) {
                if (l != null) {
                    out.add(new ReportAssets.LabelSelector(l.key(), l.value()));
                }
            }
        }
        return out;
    }

    // ---- 容器与工作负载 ----

    /** 采集容器与工作负载章节数据：合并指标快照与上报清单，无集群时返回 null。 */
    public ReportData.ContainerSection collectContainer(ScopeSnapshot scope) {
        if (metrics == null) {
            return null;
        }
        ReportData.ContainerSection sec = new ReportData.ContainerSection();
        sec.snapshotNote = "当前快照：容器指标与集群清单都是即时查询，平台不留存其历史，因此不做周期对比。";

        Map<String, ReportData.ContainerCluster> clusters = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>();
        for (Series s : queryAllLatest("k8s_cluster_up", null)) {
            String node = ReportMetrics.label(s, "node");
            String inst = ReportMetrics.label(s, "instance");
            if (node.isEmpty() || inst.isEmpty() || !hasPoints(s) || !scopeCovers(scope, node)) {
                continue;
            }
            String key = node + "|" + inst;
            if (clusters.containsKey(key)) {
                continue;
            }
            ReportData.ContainerCluster c = new ReportData.ContainerCluster();
            c.node = node;
            c.instance = inst;
            c.name = ReportMetrics.label(s, "name");
            c.version = ReportMetrics.label(s, "version");
            c.group = ReportMetrics.label(s, "group");
            c.up = ReportMetrics.lastValue(s) > 0;
            clusters.put(key, c);
            keys.add(key);
        }
        if (nodeMgr != null) {
            for (Node n : nodeMgr.listHostNodes()) {
                ReportPayload payload = nodeMgr.lastPayload(n.hostname);
                if (payload == null || payload.k8sInstances == null) {
                    continue;
                }
                for (ReportPayload.K8sInstance ki : payload.k8sInstances) {
                    if (ki == null) continue;
                    String node = ki.node == null || ki.node.isBlank() ? n.hostname : ki.node;
                    if (!scopeCovers(scope, node)) {
                        continue;
                    }
                    String inst = ki.instance == null ? "" : ki.instance;
                    String key = node + "|" + inst;
                    if (clusters.containsKey(key)) {
                        continue;
                    }
                    ReportData.ContainerCluster c = new ReportData.ContainerCluster();
                    c.node = node;
                    c.instance = inst;
                    c.name = ki.name == null ? "" : ki.name;
                    c.version = ki.version == null ? "" : ki.version;
                    c.group = ki.group == null ? "" : ki.group;
                    c.up = false;
                    clusters.put(key, c);
                    keys.add(key);
                }
            }
        }
        if (keys.isEmpty()) {
            return null;
        }
        keys.sort(String::compareTo);
        for (String k : keys) {
            ReportData.ContainerCluster c = clusters.get(k);
            if (c.up) {
                sec.clustersUp++;
            }
            sec.clusters.add(c);
        }
        sec.clustersTotal = keys.size();

        Map<String, K8sAgg> aggs = new HashMap<>();
        String[] metricNames = {
                "k8s_nodes_total", "k8s_nodes_ready", "k8s_pods_total", "k8s_pods_running",
                "k8s_pods_pending", "k8s_pods_failed", "k8s_deployments_total",
                "k8s_deployments_unhealthy", "k8s_statefulsets_total",
                "k8s_statefulsets_unhealthy", "k8s_daemonsets_total", "k8s_daemonsets_unhealthy"};
        for (String metric : metricNames) {
            for (Series s : queryAllLatest(metric, null)) {
                String node = ReportMetrics.label(s, "node");
                String inst = ReportMetrics.label(s, "instance");
                if (node.isEmpty() || inst.isEmpty() || !hasPoints(s) || !scopeCovers(scope, node)) {
                    continue;
                }
                K8sAgg a = aggs.computeIfAbsent(node + "|" + inst, k -> new K8sAgg());
                double v = ReportMetrics.lastValue(s);
                switch (metric) {
                    case "k8s_nodes_total" -> a.nodesTotal = v;
                    case "k8s_nodes_ready" -> a.nodesReady = v;
                    case "k8s_pods_total" -> a.podsTotal = v;
                    case "k8s_pods_running" -> a.podsRunning = v;
                    case "k8s_pods_pending" -> a.podsPending = v;
                    case "k8s_pods_failed" -> a.podsFailed = v;
                    case "k8s_deployments_total" -> a.depTotal = v;
                    case "k8s_deployments_unhealthy" -> a.depUnhealthy = v;
                    case "k8s_statefulsets_total" -> a.stsTotal = v;
                    case "k8s_statefulsets_unhealthy" -> a.stsUnhealthy = v;
                    case "k8s_daemonsets_total" -> a.dsTotal = v;
                    case "k8s_daemonsets_unhealthy" -> a.dsUnhealthy = v;
                    default -> {
                    }
                }
            }
        }
        Map<String, Boolean> abnormalSeen = new HashMap<>();
        for (Series s : queryAllLatest("k8s_pods_abnormal", null)) {
            String node = ReportMetrics.label(s, "node");
            String inst = ReportMetrics.label(s, "instance");
            if (node.isEmpty() || inst.isEmpty() || !hasPoints(s) || !scopeCovers(scope, node)) {
                continue;
            }
            String key = node + "|" + inst;
            abnormalSeen.put(key, true);
            aggs.computeIfAbsent(key, k -> new K8sAgg()).podsAbnormal = ReportMetrics.lastValue(s);
        }
        int depTotal = 0, depUnhealthy = 0, stsTotal = 0, stsUnhealthy = 0, dsTotal = 0, dsUnhealthy = 0;
        for (Map.Entry<String, K8sAgg> e : aggs.entrySet()) {
            K8sAgg a = e.getValue();
            sec.nodesTotal += (int) a.nodesTotal;
            sec.nodesReady += (int) a.nodesReady;
            sec.podsTotal += (int) a.podsTotal;
            sec.podsRunning += (int) a.podsRunning;
            sec.podsPending += (int) a.podsPending;
            sec.podsFailed += (int) a.podsFailed;
            if (Boolean.TRUE.equals(abnormalSeen.get(e.getKey()))) {
                sec.podsAbnormal += (int) a.podsAbnormal;
            } else {
                sec.podsAbnormal += (int) (a.podsPending + a.podsFailed);
            }
            depTotal += (int) a.depTotal;
            depUnhealthy += (int) a.depUnhealthy;
            stsTotal += (int) a.stsTotal;
            stsUnhealthy += (int) a.stsUnhealthy;
            dsTotal += (int) a.dsTotal;
            dsUnhealthy += (int) a.dsUnhealthy;
        }
        for (ReportData.ContainerWorkloadStat w : List.of(
                new ReportData.ContainerWorkloadStat("Deployment", depTotal, depUnhealthy),
                new ReportData.ContainerWorkloadStat("StatefulSet", stsTotal, stsUnhealthy),
                new ReportData.ContainerWorkloadStat("DaemonSet", dsTotal, dsUnhealthy))) {
            if (w.total > 0 || w.unhealthy > 0) {
                sec.workloads.add(w);
            }
        }
        if (assets != null) {
            List<String> nodes = scopeNodes(scope);
            List<ReportAssets.LabelSelector> labels = scopeLabels(scope);
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (String tk : List.of("pod", "workload", "service")) {
                try {
                    counts.put(tk, assets.count(new ReportAssets.AssetFilter(tk, nodes, labels, 0)));
                } catch (RuntimeException ignored) {
                }
            }
            if (!counts.isEmpty()) {
                sec.assetCounts = counts;
            }
        }
        return sec;
    }

    /** 单个 K8s 集群（node|instance）的指标聚合。 */
    private static final class K8sAgg {
        /** 节点总数与就绪数。 */
        double nodesTotal, nodesReady;
        /** Pod 总数、运行中、等待中、失败与异常数。 */
        double podsTotal, podsRunning, podsPending, podsFailed, podsAbnormal;
        /** Deployment/StatefulSet/DaemonSet 总数与异常数。 */
        double depTotal, depUnhealthy, stsTotal, stsUnhealthy, dsTotal, dsUnhealthy;
    }

    // ---- 日志 ----

    /** 采集日志章节数据：转述日志后端能力与存储现状；受限身份不展示全局存储统计。 */
    public ReportData.LogsSection collectLogs(ScopeSnapshot scope) {
        if (logs == null) {
            return null;
        }
        ReportLogs.LogCapability c = logs.capability();
        if (c == null) {
            return null;
        }
        ReportData.LogsSection sec = new ReportData.LogsSection();
        sec.backend = c.backend() == null ? "" : c.backend();
        sec.fullTextIndex = c.fullTextIndex();
        sec.fieldIndex = c.fieldIndex();
        if (c.notes() != null) {
            sec.notes = new ArrayList<>(c.notes());
        }
        ReportLogs.ScanBudget budget = c.scanBudget();
        if (budget != null) {
            sec.scanBudgetMb = (int) (budget.bytes() / (1024 * 1024));
            sec.scanBudgetLines = budget.lines();
        }
        if (scope != null && ScopeSnapshot.MODE_LIMITED.equals(scope.nodeMode)) {
            sec.storageNote = "受限身份下不展示日志存储统计：它按全局口径统计，无法按资源范围收窄。";
            return sec;
        }
        ReportLogs.StorageStats st = c.storage();
        if (st != null) {
            sec.sources = st.sources();
            sec.nodes = st.nodes();
            sec.oldestDay = st.oldestDay() == null ? "" : st.oldestDay();
            sec.newestDay = st.newestDay() == null ? "" : st.newestDay();
            sec.bytes = st.bytes();
            sec.truncated = st.truncated();
            sec.probeError = st.probeError() == null ? "" : st.probeError();
        }
        return sec;
    }

    // ---- 安全中心 ----

    /** 采集安全中心章节：基线评分统计与周期内安全事件，最多保留 20 条事件。 */
    public ReportData.SecuritySection collectSecurity(ScopeSnapshot scope, long startMs, long endMs) {
        if (secStore == null) {
            return null;
        }
        List<SecurityBaseline> baselines = secStore.baselines();
        List<SecurityEvent> events = secStore.events(0, "", "");
        ReportData.SecuritySection sec = new ReportData.SecuritySection();
        sec.lowScores = new LinkedHashMap<>();
        double sumScore = 0;
        int scored = 0;
        for (SecurityBaseline b : baselines) {
            if (b == null || !scopeCovers(scope, b.node)) {
                continue;
            }
            scored++;
            sumScore += b.score;
            if (b.score < 70) {
                sec.riskNodes.add(b.node == null ? "" : b.node);
                sec.lowScores.put(b.node == null ? "" : b.node, b.score);
            }
        }
        if (scored > 0) {
            sec.nodeCount = scored;
            sec.avgScore = round1(sumScore / scored);
        }
        sec.lowScoreNodes = sec.riskNodes.size();
        for (SecurityEvent e : events) {
            if (e == null || !scopeCovers(scope, e.node)) {
                continue;
            }
            if (e.timestamp < startMs || e.timestamp > endMs) {
                continue;
            }
            if ("critical".equals(e.severity)) {
                sec.criticalEvents++;
            } else if ("warning".equals(e.severity)) {
                sec.warningEvents++;
            }
            String cat = e.category == null ? "" : e.category.toLowerCase(Locale.ROOT);
            String msg = e.message == null ? "" : e.message.toUpperCase(Locale.ROOT);
            if (cat.contains("cve") || msg.contains("CVE")) {
                sec.cveCount++;
            }
            sec.events.add(e);
        }
        if (sec.events.size() > 20) {
            sec.events = new ArrayList<>(sec.events.subList(0, 20));
        }
        sec.hasData = scored > 0 || !sec.events.isEmpty();
        return sec;
    }

    /** 把安全事件与低分节点转换为报告发现项。 */
    private static List<ReportData.Finding> buildSecurityFindings(ReportData.SecuritySection sec) {
        List<ReportData.Finding> out = new ArrayList<>();
        if (sec == null) {
            return out;
        }
        for (SecurityEvent e : sec.events) {
            String sev = "info";
            if ("critical".equals(e.severity)) sev = "critical";
            else if ("warning".equals(e.severity)) sev = "warning";
            out.add(finding(sev, "安全中心", e.node,
                    "安全事件：" + (e.category == null ? "" : e.category),
                    (e.message == null ? "" : e.message) + "（来源："
                            + (e.sourceLocation == null ? "" : e.sourceLocation) + "）",
                    "",
                    "结合安全中心对应事件的处理建议及时处置，必要时联动封禁或隔离。"));
        }
        for (Map.Entry<String, Double> e : sec.lowScores.entrySet()) {
            String node = e.getKey();
            double score = e.getValue() == null ? 0 : e.getValue();
            out.add(finding("warning", "安全中心", node,
                    node + " 安全基线评分偏低",
                    String.format(Locale.ROOT, "安全基线评分 %d，低于阈值 70，存在配置或漏洞风险。", (int) score),
                    "",
                    "进入安全中心查看基线检查明细，按项修复后重新评估评分。"));
        }
        return out;
    }

    // ---- 结论与环比 ----

    /** 根据主机健康分与发现项级别生成总体结论、评级与 Top 风险。 */
    private ReportData.Conclusion buildConclusion(List<ReportData.NodeStat> nodes,
                                                  List<ReportData.Finding> findings) {
        ReportData.Conclusion c = new ReportData.Conclusion();
        c.severityCounts = new LinkedHashMap<>();
        c.severityCounts.put("critical", 0);
        c.severityCounts.put("warning", 0);
        c.severityCounts.put("info", 0);
        for (ReportData.Finding f : findings) {
            c.severityCounts.merge(f.severity, 1, Integer::sum);
            c.totalFindings++;
        }
        double sumHost = 0;
        int onlineCnt = 0;
        for (ReportData.NodeStat n : nodes) {
            if ("online".equals(n.status)) {
                sumHost += n.healthScore;
                onlineCnt++;
            }
        }
        if (onlineCnt > 0) {
            c.score = round1(sumHost / onlineCnt);
        }
        String rating = "健康", cls = "healthy";
        if (c.severityCounts.getOrDefault("critical", 0) > 0) {
            rating = "预警";
            cls = "critical";
        } else if (c.severityCounts.getOrDefault("warning", 0) > 0) {
            rating = "关注";
            cls = "warning";
        }
        c.rating = rating;
        c.ratingClass = cls;
        for (ReportData.Finding f : findings) {
            if ("critical".equals(f.severity) || "warning".equals(f.severity)) {
                c.topRisks.add("[" + f.resource + "] " + f.title);
            }
            if (c.topRisks.size() >= 5) {
                break;
            }
        }
        c.summary = String.format(Locale.ROOT,
                "本周期共纳管 %d 台主机（在线 %d），发现 %d 项风险（严重 %d / 警告 %d / 提示 %d）。综合健康评分 %.0f 分，整体评级：%s。",
                nodes.size(), onlineCnt, c.totalFindings,
                c.severityCounts.getOrDefault("critical", 0),
                c.severityCounts.getOrDefault("warning", 0),
                c.severityCounts.getOrDefault("info", 0), c.score, rating);
        return c;
    }

    /**
     * 计算时间窗口内的全局聚合指标（CPU/内存均值、磁盘峰值均值、健康分与在线率），
     * 用于与上一周期对比。
     *
     * @return [cpuAvg, memAvg, diskMaxAvg, healthAvg, onlineRate]
     */
    private double[] windowAgg(long startMs, long endMs) {
        List<Node> nodes = nodeMgr == null ? List.of() : nodeMgr.listHostNodes();
        if (nodes.isEmpty()) {
            return new double[]{0, 0, 0, 0, 0};
        }
        int on = 0;
        double sCpu = 0, sMem = 0, sDisk = 0, sHealth = 0;
        for (Node n : nodes) {
            ReportData.NodeStat ns = new ReportData.NodeStat();
            ns.status = n.status == null ? "" : n.status;
            List<Series> cpu = queryRange(n.hostname, "cpu_usage", startMs, endMs, ONE_HOUR_MS);
            if (!cpu.isEmpty()) {
                double[] am = avgMax(cpu);
                ns.cpuAvg = am[0];
                ns.cpuMax = am[1];
            }
            List<Series> mem = queryRange(n.hostname, "mem_used_percent", startMs, endMs, ONE_HOUR_MS);
            if (!mem.isEmpty()) {
                double[] am = avgMax(mem);
                ns.memAvg = am[0];
                ns.memMax = am[1];
            }
            List<Series> disk = queryRange(n.hostname, "disk_used_percent", startMs, endMs, ONE_HOUR_MS);
            if (!disk.isEmpty()) {
                double[] am = avgMax(disk);
                ns.diskAvg = am[0];
                ns.diskMax = am[1];
            }
            evalHostHealth(ns);
            if ("online".equals(n.status)) {
                on++;
                sCpu += ns.cpuAvg;
                sMem += ns.memAvg;
                sDisk += ns.diskMax;
                sHealth += ns.healthScore;
            }
        }
        int onN = on == 0 ? 1 : on;
        return new double[]{
                sCpu / onN, sMem / onN, sDisk / onN, sHealth / onN,
                (double) on / nodes.size() * 100};
    }

    /** 构建本期与上一等长周期的指标对比。 */
    private ReportData.Comparison buildComparison(long startMs, long endMs,
                                                  List<ReportData.NodeStat> nodes,
                                                  ReportData.Summary summary) {
        long dur = endMs - startMs;
        double[] prev = windowAgg(startMs - dur, startMs);
        double sumHealth = 0;
        int online = 0;
        for (ReportData.NodeStat n : nodes) {
            if ("online".equals(n.status)) {
                sumHealth += n.healthScore;
                online++;
            }
        }
        double curHealth = online > 0 ? round1(sumHealth / online) : 0;
        double curOnline = summary.total > 0
                ? round1((double) summary.online / summary.total * 100) : 0;
        ReportData.Comparison cp = new ReportData.Comparison();
        cp.onlineRate = curOnline;
        cp.prevOnlineRate = round1(prev[4]);
        cp.cpuAvg = summary.cpuAvg;
        cp.prevCpuAvg = prev[0];
        cp.memAvg = summary.memAvg;
        cp.prevMemAvg = prev[1];
        cp.diskMax = summary.diskMax;
        cp.prevDiskMax = prev[2];
        cp.healthScore = curHealth;
        cp.prevHealthScore = round1(prev[3]);
        return cp;
    }

    // ---- 中间件 ----

    /** 按内置规格采集各类中间件实例的存活、关键指标、状态与连接趋势。 */
    private List<ReportData.MwInstance> collectMiddleware(ScopeSnapshot scope, long startMs, long endMs, long step) {
        List<ReportData.MwInstance> out = new ArrayList<>();
        if (metrics == null) {
            return out;
        }
        for (MiddlewareReportSpecs.Spec spec : MiddlewareReportSpecs.ALL) {
            List<Series> upSeries = queryAllLatest(spec.upMetric(),
                    spec.upLabels() == null ? Map.of() : spec.upLabels());
            if (upSeries.isEmpty()) {
                continue;
            }
            Map<String, Map<String, Double>> latest = new HashMap<>();
            for (String m : spec.keyMetrics()) {
                latest.put(m, latestByInstance(m));
            }
            for (Series s : upSeries) {
                String node = ReportMetrics.label(s, "node");
                if (!scopeCovers(scope, node)) {
                    continue;
                }
                String inst = ReportMetrics.label(s, "instance");
                boolean up = hasPoints(s) && ReportMetrics.lastValue(s) > 0;
                if (spec.presenceUp()) {
                    up = true;
                }
                String key = node + "|" + inst;
                ReportData.MwInstance mi = new ReportData.MwInstance();
                mi.type = spec.key();
                mi.node = node;
                mi.instance = inst;
                mi.role = ReportMetrics.label(s, "role");
                mi.topology = ReportMetrics.label(s, "topology");
                mi.version = ReportMetrics.label(s, "version");
                mi.up = up;
                final String fkey = key;
                java.util.function.ToDoubleFunction<String> lv = m -> {
                    if (m == null) return 0;
                    Map<String, Double> mm = latest.get(m);
                    if (mm == null) return 0;
                    Double v = mm.get(fkey);
                    return v == null ? 0 : v;
                };
                mi.connUsed = lv.applyAsDouble(spec.connMetric());
                if (spec.throughputMetric() != null && !spec.throughputMetric().isEmpty()) {
                    mi.throughput = lv.applyAsDouble(spec.throughputMetric());
                }
                switch (spec.key()) {
                    case "redis" -> {
                        mi.connMax = lv.applyAsDouble("redis_maxclients");
                        mi.memPct = lv.applyAsDouble("redis_used_memory_percent");
                        mi.memUsedMb = lv.applyAsDouble("redis_used_memory") / 1e6;
                        mi.hitRate = lv.applyAsDouble("redis_hit_rate");
                        mi.respTime = lv.applyAsDouble("redis_cmd_latency_ms");
                        double lag = lv.applyAsDouble("redis_replication_lag");
                        if (lag > 0) {
                            mi.extra = String.format(Locale.ROOT, "主从复制延迟 %.1fs", lag);
                        }
                    }
                    case "mysql" -> {
                        mi.connMax = lv.applyAsDouble("mysql_max_connections");
                        mi.hitRate = lv.applyAsDouble("mysql_innodb_buffer_pool_hit_rate");
                        mi.respTime = lv.applyAsDouble("mysql_query_latency_ms");
                        double slaveLag = lv.applyAsDouble("mysql_seconds_behind_master");
                        double slow = lv.applyAsDouble("mysql_slow_queries");
                        List<String> parts = new ArrayList<>();
                        if (slaveLag > 0) parts.add(String.format(Locale.ROOT, "主从延迟 %.1fs", slaveLag));
                        if (slow > 0) parts.add(String.format(Locale.ROOT, "慢查询 %d", (int) slow));
                        mi.extra = String.join("；", parts);
                    }
                    case "postgres" -> {
                        mi.connMax = lv.applyAsDouble("postgres_max_connections");
                        mi.hitRate = lv.applyAsDouble("postgres_cache_hit_ratio");
                        mi.respTime = lv.applyAsDouble("postgres_query_latency_ms");
                        double lag = lv.applyAsDouble("postgres_replication_lag_bytes");
                        if (lag > 0) {
                            mi.extra = String.format(Locale.ROOT, "复制延迟 %.0fB", lag);
                        }
                    }
                    case "nginx" -> {
                        mi.connUsed = lv.applyAsDouble("nginx_active_connections");
                        double rate = lv.applyAsDouble("nginx_access_requests_rate");
                        if (rate > 0) {
                            mi.extra = String.format(Locale.ROOT, "请求速率 %.1f 次/s", rate);
                        }
                    }
                    case "kafka" -> {
                        double brokers = lv.applyAsDouble("kafka_broker_count");
                        mi.connUsed = brokers;
                        mi.connMax = brokers;
                        List<String> kp = new ArrayList<>();
                        double v = lv.applyAsDouble("kafka_offline_partitions");
                        if (v > 0) kp.add(String.format(Locale.ROOT, "离线分区 %d", (int) v));
                        v = lv.applyAsDouble("kafka_under_replicated_partitions");
                        if (v > 0) kp.add(String.format(Locale.ROOT, "欠副本分区 %d", (int) v));
                        v = lv.applyAsDouble("kafka_consumer_lag");
                        if (v > 0) kp.add(String.format(Locale.ROOT, "消费滞后 %.0f", v));
                        v = lv.applyAsDouble("kafka_active_controller_count");
                        if (v != 1) kp.add(String.format(Locale.ROOT, "活跃控制器 %d（应为1）", (int) v));
                        mi.extra = String.join("；", kp);
                    }
                    case "rocketmq" -> {
                        double brokers = lv.applyAsDouble("rocketmq_broker_count");
                        mi.connUsed = brokers;
                        mi.connMax = brokers;
                        List<String> rp = new ArrayList<>();
                        double v = lv.applyAsDouble("rocketmq_message_accumulation");
                        if (v > 0) rp.add(String.format(Locale.ROOT, "消息堆积 %d", (int) v));
                        v = lv.applyAsDouble("rocketmq_consumer_lag");
                        if (v > 0) rp.add(String.format(Locale.ROOT, "消费滞后 %.0f", v));
                        mi.extra = String.join("；", rp);
                    }
                    case "mongodb" -> {
                        double cur = lv.applyAsDouble("mongodb_connections_current");
                        double avail = lv.applyAsDouble("mongodb_connections_available");
                        mi.connUsed = cur;
                        mi.connMax = cur + avail;
                        List<String> mp = new ArrayList<>();
                        double h = lv.applyAsDouble("mongodb_repl_health");
                        if (h > 0 && h < 1) mp.add(String.format(Locale.ROOT, "复制健康 %.2f（异常）", h));
                        double v = lv.applyAsDouble("mongodb_repl_lag");
                        if (v > 0) mp.add(String.format(Locale.ROOT, "复制延迟 %.1fs", v));
                        mi.extra = String.join("；", mp);
                    }
                    case "k8s" -> {
                        double nt = lv.applyAsDouble("k8s_nodes_total");
                        double nr = lv.applyAsDouble("k8s_nodes_ready");
                        mi.connUsed = nr;
                        mi.connMax = nt;
                        List<String> kdp = new ArrayList<>();
                        if (nt > 0 && nr < nt) kdp.add(String.format(Locale.ROOT, "未就绪节点 %d", (int) (nt - nr)));
                        double v = lv.applyAsDouble("k8s_pods_failed");
                        if (v > 0) kdp.add(String.format(Locale.ROOT, "失败 Pod %d", (int) v));
                        v = lv.applyAsDouble("k8s_pods_pending");
                        if (v > 0) kdp.add(String.format(Locale.ROOT, "Pending Pod %d", (int) v));
                        v = lv.applyAsDouble("k8s_deployments_unhealthy");
                        if (v > 0) kdp.add(String.format(Locale.ROOT, "异常 Deployment %d", (int) v));
                        mi.extra = String.join("；", kdp);
                    }
                    case "docker" -> {
                        double total = lv.applyAsDouble("docker_containers_total");
                        double running = lv.applyAsDouble("docker_containers_running");
                        mi.connUsed = running;
                        mi.connMax = total;
                        List<String> dp = new ArrayList<>();
                        double v = lv.applyAsDouble("docker_containers_stopped");
                        if (v > 0) dp.add(String.format(Locale.ROOT, "已停止容器 %d", (int) v));
                        mi.extra = String.join("；", dp);
                    }
                    default -> {
                    }
                }
                for (String m : spec.keyMetrics()) {
                    Map<String, Double> mm = latest.get(m);
                    if (mm != null && mm.containsKey(key)) {
                        mi.metrics.put(m, mm.get(key));
                    }
                }
                if (mi.connMax > 0) {
                    mi.connPct = round1(mi.connUsed / mi.connMax * 100);
                }
                mi.status = evalMwStatus(mi);
                if (up && !node.isEmpty() && spec.connMetric() != null && !spec.connMetric().isEmpty()) {
                    Map<String, String> labels = new LinkedHashMap<>();
                    if (!inst.isEmpty()) {
                        labels.put("instance", inst);
                    }
                    List<Series> range = queryRange(node, spec.connMetric(), startMs, endMs, step);
                    if (!range.isEmpty()) {
                        mi.trend = ReportMetrics.toPoints(range);
                    }
                }
                out.add(mi);
            }
        }
        return out;
    }

    /** 读取某指标各实例（node|instance）的最新值。 */
    private Map<String, Double> latestByInstance(String metric) {
        Map<String, Double> out = new HashMap<>();
        for (Series s : queryAllLatest(metric, null)) {
            String node = ReportMetrics.label(s, "node");
            String inst = ReportMetrics.label(s, "instance");
            if (node.isEmpty() && inst.isEmpty()) {
                continue;
            }
            if (hasPoints(s)) {
                out.put(node + "|" + inst, ReportMetrics.lastValue(s));
            }
        }
        return out;
    }

    // ---- 健康评估与发现项 ----

    /** 按 CPU/内存/磁盘峰值、负载与在线状态扣分计算主机健康分与健康级别。 */
    private static void evalHostHealth(ReportData.NodeStat ns) {
        double score = 100.0;
        if (ns.cpuMax >= CPU_CRIT) score -= 30;
        else if (ns.cpuMax >= CPU_WARN) score -= 15;
        if (ns.memMax >= MEM_CRIT) score -= 30;
        else if (ns.memMax >= MEM_WARN) score -= 12;
        if (ns.diskMax >= DISK_CRIT) score -= 25;
        else if (ns.diskMax >= DISK_WARN) score -= 10;
        if (ns.loadAvg >= 8) score -= 20;
        else if (ns.loadAvg >= 4) score -= 8;
        if (!"online".equals(ns.status)) score -= 40;
        if (score < 0) score = 0;
        ns.healthScore = round1(score);
        if (score < 60) ns.health = "critical";
        else if (score < 85) ns.health = "warning";
        else ns.health = "healthy";
    }

    /** 按中间件类型评估实例健康状态（offline/healthy/warning/critical）。 */
    private static String evalMwStatus(ReportData.MwInstance mi) {
        if (!mi.up) {
            return "offline";
        }
        String worst = "healthy";
        if ("redis".equals(mi.type)) {
            if (mi.memPct >= REDIS_MEM_CRIT) worst = "critical";
            else if (mi.memPct >= REDIS_MEM_WARN && !"critical".equals(worst)) worst = "warning";
            if (mi.hitRate > 0 && mi.hitRate < HIT_CRIT) worst = "critical";
            else if (mi.hitRate > 0 && mi.hitRate < HIT_WARN && !"critical".equals(worst)) worst = "warning";
            if (mi.respTime >= REDIS_LAT_CRIT) worst = "critical";
            else if (mi.respTime >= REDIS_LAT_WARN && !"critical".equals(worst)) worst = "warning";
        } else if ("mysql".equals(mi.type) || "postgres".equals(mi.type)) {
            if (mi.connPct >= CONN_CRIT) worst = "critical";
            else if (mi.connPct >= CONN_WARN && !"critical".equals(worst)) worst = "warning";
            if (mi.hitRate > 0 && mi.hitRate < HIT_CRIT) worst = "critical";
            else if (mi.hitRate > 0 && mi.hitRate < HIT_WARN && !"critical".equals(worst)) worst = "warning";
            if (mi.respTime >= DB_LAT_CRIT) worst = "critical";
            else if (mi.respTime >= DB_LAT_WARN && !"critical".equals(worst)) worst = "warning";
        }
        return worst;
    }

    /** 构造报告发现项，null 文本字段归一化为空字符串。 */
    private static ReportData.Finding finding(String sev, String category, String resource,
                                              String title, String detail, String impact, String suggestion) {
        ReportData.Finding f = new ReportData.Finding();
        f.severity = sev;
        f.category = category;
        f.resource = resource == null ? "" : resource;
        f.title = title;
        f.detail = detail;
        f.impact = impact == null ? "" : impact;
        f.suggestion = suggestion == null ? "" : suggestion;
        return f;
    }

    /** 根据主机与中间件统计生成风险发现项，按级别排序。 */
    private List<ReportData.Finding> buildFindings(List<ReportData.NodeStat> nodes,
                                                   List<ReportData.MwInstance> mw) {
        List<ReportData.Finding> fs = new ArrayList<>();
        Map<String, Integer> sevRank = Map.of("critical", 0, "warning", 1, "info", 2);
        for (ReportData.NodeStat n : nodes) {
            if (!"online".equals(n.status)) {
                fs.add(finding("critical", "主机资源", n.name, "主机离线",
                        String.format(Locale.ROOT, "主机 %s（%s）在巡检周期内状态为离线，最近一次上报时间为 %s，期间无监控数据回传。",
                                n.name, n.ip, relTime(n.lastSeen)),
                        "该主机上的所有业务与中间件指标不可见，发生故障时无法及时感知，存在监控盲区。",
                        "检查该主机的 yingzhao-agent 进程是否存活（systemctl status yingzhao-agent）、主机网络连通性与到 Server 的链路；若已主动下线请确认维护窗口配置。"));
                continue;
            }
            if (n.cpuMax >= CPU_WARN) {
                String sev = n.cpuMax >= CPU_CRIT ? "critical" : "warning";
                fs.add(finding(sev, "主机资源", n.name, "CPU 使用率偏高",
                        String.format(Locale.ROOT, "主机 %s 巡检周期内 CPU 平均 %.1f%%、峰值 %.1f%%，多个采样点处于高位。",
                                n.name, n.cpuAvg, n.cpuMax),
                        "CPU 持续高位会导致进程调度延迟、请求排队与响应变慢，极端情况下触发进程超时或连锁雪崩。",
                        "登录该机使用 `top`/`pidstat -u 1` 定位高 CPU 进程，排查异常批处理或死循环；必要时垂直扩容 CPU 或水平扩容；建议对 cpu_usage 配置 70%/85% 阈值告警提前预警。"));
            }
            if (n.memMax >= MEM_WARN) {
                String sev = n.memMax >= MEM_CRIT ? "critical" : "warning";
                fs.add(finding(sev, "主机资源", n.name, "内存使用率偏高",
                        String.format(Locale.ROOT, "主机 %s 巡检周期内内存平均 %.1f%%、峰值 %.1f%%。",
                                n.name, n.memAvg, n.memMax),
                        "内存接近上限会触发系统 OOM Killer 随机终止进程，造成服务中断与数据不一致。",
                        "使用 `free -h`/`smem` 排查内存占用最大的进程，确认是否存在内存泄漏；调优应用堆/JVM 参数或容器内存限制；必要时扩容内存并配置 mem_usage 告警。"));
            }
            if (n.diskMax >= DISK_WARN) {
                String sev = n.diskMax >= DISK_CRIT ? "critical" : "warning";
                fs.add(finding(sev, "主机资源", n.name, "磁盘使用率偏高",
                        String.format(Locale.ROOT, "主机 %s 巡检周期内磁盘使用率平均 %.1f%%、峰值 %.1f%%，剩余可用空间受限。",
                                n.name, n.diskAvg, n.diskMax),
                        "磁盘写满将导致日志/数据无法落盘、数据库写入失败、应用异常甚至宕机。",
                        "使用 `df -h`/`du -sh` 定位大目录，清理过期日志与临时文件、归档冷数据；对核心挂载配置 disk_usage 阈值告警并规划磁盘扩容。"));
            }
            if (n.loadAvg >= 1) {
                fs.add(finding("warning", "主机资源", n.name, "系统负载偏高",
                        String.format(Locale.ROOT, "主机 %s 最近系统负载 load1 为 %.2f，处于较高水平。", n.name, n.loadAvg),
                        "高负载通常意味着 CPU 或 IO 资源出现瓶颈，系统吞吐下降、请求排队。",
                        "结合 CPU/磁盘 IO 指标定位瓶颈来源（计算密集型或 IO 等待），针对性扩容或优化；负载持续高位时核查 top 中 D 状态（IO 等待）进程。"));
            }
        }
        for (ReportData.MwInstance m : mw) {
            String name = m.type + "/" + m.instance;
            if (!m.up) {
                fs.add(finding("critical", "中间件", name, "中间件实例离线",
                        String.format(Locale.ROOT, "中间件实例 %s（类型 %s，节点 %s）探活失败，当前处于离线状态。",
                                m.instance, m.type, m.node),
                        "依赖该实例的业务功能受影响，可能出现缓存/查询失败或降级。",
                        "检查实例进程状态与端口监听、网络连通性与访问凭证；若为复制集群请确认主从同步状态；恢复后关注连接数、命中率是否回到正常水平。"));
                continue;
            }
            switch (m.type) {
                case "redis" -> {
                    if (m.hitRate > 0 && m.hitRate < HIT_WARN) {
                        String sev = m.hitRate < HIT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "Redis 缓存命中率偏低",
                                String.format(Locale.ROOT, "Redis 实例 %s 命中率仅 %.1f%%，未命中请求将回源至后端存储。",
                                        m.instance, m.hitRate),
                                "命中率下降会显著增加后端数据库压力，并使依赖缓存的接口响应变慢。",
                                "检查 maxmemory 是否过小导致频繁驱逐；确认淘汰策略（建议 allkeys-lru）；排查大 key/热 key 与业务 key 设计；监控 redis_evicted_keys 与 rejected_connections。"));
                    }
                    if (m.memPct >= REDIS_MEM_WARN) {
                        String sev = m.memPct >= REDIS_MEM_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "Redis 内存使用率偏高",
                                String.format(Locale.ROOT, "Redis 实例 %s 内存使用率 %.1f%%（约 %.0fMB），接近 maxmemory 上限。",
                                        m.instance, m.memPct, m.memUsedMb),
                                "内存接近上限会触发 key 驱逐甚至拒绝写入，命中率下降并可能出现写入失败。",
                                "适当上调 maxmemory（确保宿主机内存余量充足）；清理无效/过期数据；设置合理淘汰策略；持续监控 used_memory 与 evicted_keys。"));
                    }
                    if (m.respTime >= REDIS_LAT_WARN) {
                        String sev = m.respTime >= REDIS_LAT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "Redis 命令响应时间偏高",
                                String.format(Locale.ROOT, "Redis 实例 %s 命令平均响应时间 %.2fms，高于常态水平。",
                                        m.instance, m.respTime),
                                "命令时延升高会使调用方超时、链路整体变慢，影响上游业务 RT。",
                                "排查慢命令（如 keys *、大 key、复杂 Lua）；检查网络与持久化阻塞（AOF/RDB fork）；对热 key 做本地/客户端缓存分散压力。"));
                    }
                }
                case "mysql" -> {
                    if (m.connPct >= CONN_WARN) {
                        String sev = m.connPct >= CONN_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "MySQL 连接数使用率偏高",
                                String.format(Locale.ROOT, "MySQL 实例 %s 连接数使用率 %.1f%%（%.0f/%.0f），接近 max_connections 上限。",
                                        m.instance, m.connPct, m.connUsed, m.connMax),
                                "连接耗尽会导致新连接被拒绝（Too many connections），应用报错或无法建立数据库连接。",
                                "排查并优化连接池配置与空闲连接回收；定位长期占用连接的事务/慢查询；必要时调大 max_connections（受系统 ulimit 与内存约束）；配置连接数阈值告警。"));
                    }
                    if (m.hitRate > 0 && m.hitRate < HIT_WARN) {
                        String sev = m.hitRate < HIT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "MySQL InnoDB 缓冲池命中率偏低",
                                String.format(Locale.ROOT, "MySQL 实例 %s InnoDB 缓冲池命中率 %.1f%%，低于推荐值。",
                                        m.instance, m.hitRate),
                                "缓冲池命中率下降会增加磁盘 IO，查询延迟上升，数据库整体吞吐受限。",
                                "适当增大 innodb_buffer_pool_size（建议不超过物理内存的 75%）；排查全表扫描与大结果集查询；结合慢查询日志优化索引。"));
                    }
                    if (m.respTime >= DB_LAT_WARN) {
                        String sev = m.respTime >= DB_LAT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "MySQL 平均语句响应时间偏高",
                                String.format(Locale.ROOT, "MySQL 实例 %s 平均语句响应时间 %.2fms，高于常态水平。",
                                        m.instance, m.respTime),
                                "SQL 时延升高会拖慢调用方 RT，高并发下引发请求堆积与超时，影响上游业务。",
                                "结合 performance_schema.events_statements_summary_by_digest 定位高耗时 SQL 类型；优化索引与执行计划；排查锁等待、全表扫描与临时表落盘；必要时扩容或读写分离。"));
                    }
                }
                case "postgres" -> {
                    if (m.connPct >= CONN_WARN) {
                        String sev = m.connPct >= CONN_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "PostgreSQL 连接数使用率偏高",
                                String.format(Locale.ROOT, "PostgreSQL 实例 %s 连接数使用率 %.1f%%（%.0f/%.0f）。",
                                        m.instance, m.connPct, m.connUsed, m.connMax),
                                "连接接近上限会造成新连接被拒绝，应用出现连接获取失败。",
                                "优化连接池（如 pgbouncer）与空闲连接回收；排查长事务；必要时调大 max_connections；配置连接数阈值告警。"));
                    }
                    if (m.hitRate > 0 && m.hitRate < HIT_WARN) {
                        String sev = m.hitRate < HIT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "PostgreSQL 缓存命中率偏低",
                                String.format(Locale.ROOT, "PostgreSQL 实例 %s 缓存命中率 %.1f%%。",
                                        m.instance, m.hitRate),
                                "缓存命中率下降增加磁盘读取，查询性能下降。",
                                "适当增大 shared_buffers；排查大表顺序扫描；结合 pg_stat_statements 优化高频 SQL 与索引。"));
                    }
                    if (m.respTime >= DB_LAT_WARN) {
                        String sev = m.respTime >= DB_LAT_CRIT ? "critical" : "warning";
                        fs.add(finding(sev, "中间件", name, "PostgreSQL 平均语句响应时间偏高",
                                String.format(Locale.ROOT, "PostgreSQL 实例 %s 平均语句响应时间 %.2fms，高于常态水平。",
                                        m.instance, m.respTime),
                                "SQL 时延升高会拖慢调用方 RT，高并发下引发请求堆积与超时，影响上游业务。",
                                "结合 pg_stat_statements 定位高耗时 SQL 与执行计划；优化索引、避免全表扫描与顺序扫描；排查锁等待与长事务；必要时扩容或读写分离。"));
                    }
                }
                case "kafka" -> {
                    double offline = m.metrics.getOrDefault("kafka_offline_partitions", 0.0);
                    if (offline > 0) {
                        fs.add(finding("critical", "中间件", name, m.instance + " 存在离线分区",
                                String.format(Locale.ROOT, "离线分区数 %d，可能导致数据不可用。", (int) offline), "", ""));
                    }
                    double ur = m.metrics.getOrDefault("kafka_under_replicated_partitions", 0.0);
                    if (ur > 0) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 存在欠副本分区",
                                String.format(Locale.ROOT, "欠副本分区数 %d，副本同步异常。", (int) ur), "", ""));
                    }
                    double lag = m.metrics.getOrDefault("kafka_consumer_lag", 0.0);
                    if (lag > 100000) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 消费滞后偏高",
                                String.format(Locale.ROOT, "消费滞后 %.0f 条，消费能力或下游处理存在瓶颈。", lag), "", ""));
                    }
                    double ctrl = m.metrics.getOrDefault("kafka_active_controller_count", 0.0);
                    if (ctrl != 1) {
                        fs.add(finding("critical", "中间件", name, m.instance + " 控制器状态异常",
                                String.format(Locale.ROOT, "活跃控制器数 %d（应为 1），集群选主异常。", (int) ctrl), "", ""));
                    }
                }
                case "rocketmq" -> {
                    double acc = m.metrics.getOrDefault("rocketmq_message_accumulation", 0.0);
                    if (acc > 0) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 消息堆积",
                                String.format(Locale.ROOT, "消息堆积 %d 条，消费速率不足。", (int) acc), "", ""));
                    }
                    double lag = m.metrics.getOrDefault("rocketmq_consumer_lag", 0.0);
                    if (lag > 100000) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 消费滞后偏高",
                                String.format(Locale.ROOT, "消费滞后 %.0f 条。", lag), "", ""));
                    }
                }
                case "mongodb" -> {
                    double h = m.metrics.getOrDefault("mongodb_repl_health", 0.0);
                    if (h > 0 && h < 1) {
                        fs.add(finding("critical", "中间件", name, m.instance + " 复制健康异常",
                                String.format(Locale.ROOT, "复制健康度 %.2f（正常为 1），副本集异常。", h), "", ""));
                    }
                    double lag = m.metrics.getOrDefault("mongodb_repl_lag", 0.0);
                    if (lag > 30) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 复制延迟偏高",
                                String.format(Locale.ROOT, "复制延迟 %.1fs。", lag), "", ""));
                    }
                    double cur = m.metrics.getOrDefault("mongodb_connections_current", 0.0);
                    if (cur > 0) {
                        double avail = m.metrics.getOrDefault("mongodb_connections_available", 0.0);
                        if (cur + avail > 0 && cur / (cur + avail) > 0.9) {
                            fs.add(finding("warning", "中间件", name, m.instance + " 连接使用率偏高",
                                    String.format(Locale.ROOT, "当前连接 %d，可用 %d，使用率 %.0f%%。",
                                            (int) cur, (int) avail, cur / (cur + avail) * 100), "", ""));
                        }
                    }
                }
                case "k8s" -> {
                    double nt = m.metrics.getOrDefault("k8s_nodes_total", 0.0);
                    double nr = m.metrics.getOrDefault("k8s_nodes_ready", 0.0);
                    if (nt > 0 && nr < nt) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 集群存在未就绪节点",
                                String.format(Locale.ROOT, "节点总数 %d，就绪 %d。", (int) nt, (int) nr), "", ""));
                    }
                    double v = m.metrics.getOrDefault("k8s_pods_failed", 0.0);
                    if (v > 0) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 存在失败 Pod",
                                String.format(Locale.ROOT, "失败 Pod 数 %d。", (int) v), "", ""));
                    }
                    v = m.metrics.getOrDefault("k8s_deployments_unhealthy", 0.0);
                    if (v > 0) {
                        fs.add(finding("warning", "中间件", name, m.instance + " 存在异常 Deployment",
                                String.format(Locale.ROOT, "异常 Deployment 数 %d。", (int) v), "", ""));
                    }
                }
                case "docker" -> {
                    double v = m.metrics.getOrDefault("docker_containers_stopped", 0.0);
                    if (v > 0) {
                        fs.add(finding("info", "中间件", name, m.instance + " 存在已停止容器",
                                String.format(Locale.ROOT, "已停止容器 %d 个。", (int) v), "", ""));
                    }
                }
                default -> {
                }
            }
            if (m.extra != null && (m.extra.contains("主从延迟") || m.extra.contains("复制延迟"))) {
                fs.add(finding("warning", "中间件", name, "复制延迟",
                        String.format(Locale.ROOT, "中间件实例 %s 存在复制延迟：%s。", m.instance, m.extra),
                        "读从库可能读到陈旧数据，存在数据一致性风险；延迟持续扩大可能引发复制中断。",
                        "排查主库写入压力与从库硬件/IO 瓶颈，确认复制线程状态（SHOW REPLICA STATUS / pg_stat_replication）与网络带宽；对强一致读改走主库。"));
            }
        }
        fs.sort(Comparator.comparingInt(f -> sevRank.getOrDefault(f.severity, 3)));
        return fs;
    }

    // ---- 工具 ----

    /** 判断序列是否至少包含一个数据点。 */
    private static boolean hasPoints(Series s) {
        return s != null && s.points() != null && !s.points().isEmpty();
    }

    /** 读取序列标签，缺失或为空时返回 fallback。 */
    private static String labelOr(Series s, String key, String fallback) {
        String v = ReportMetrics.label(s, key);
        return v == null || v.isEmpty() ? fallback : v;
    }

    /**
     * 计算多条序列全部数据点的平均值与最大值。
     *
     * @return [avg, max]，均保留一位小数
     */
    private static double[] avgMax(List<Series> series) {
        double sum = 0;
        long cnt = 0;
        double max = 0;
        if (series != null) {
            for (Series s : series) {
                if (s == null || s.points() == null) continue;
                for (Point p : s.points()) {
                    sum += p.value();
                    cnt++;
                    if (p.value() > max) max = p.value();
                }
            }
        }
        double avg = cnt > 0 ? sum / cnt : 0;
        return new double[]{round1(avg), round1(max)};
    }

    /** 取首条含数据点序列的最新值，全部为空时返回 null。 */
    private static Double lastValue(List<Series> series) {
        if (series == null) return null;
        for (Series s : series) {
            if (hasPoints(s)) {
                return ReportMetrics.lastValue(s);
            }
        }
        return null;
    }

    /** 把时间戳格式化为相对当前时间的可读文本（刚刚/N 分钟前/N 小时前/N 天前）。 */
    private String relTime(long ms) {
        if (ms == 0) {
            return "未知";
        }
        long d = clock.getAsLong() - ms;
        if (d < 0) d = 0;
        if (d < 60_000L) return "刚刚";
        if (d < 3_600_000L) return String.format(Locale.ROOT, "%.0f 分钟前", d / 60000.0);
        if (d < 86_400_000L) return String.format(Locale.ROOT, "%.0f 小时前", d / 3600000.0);
        return String.format(Locale.ROOT, "%.0f 天前", d / 86400000.0);
    }

    /** 四舍五入保留一位小数。 */
    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
