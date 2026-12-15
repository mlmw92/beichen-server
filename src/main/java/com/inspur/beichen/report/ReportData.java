package com.inspur.beichen.report;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.inspur.beichen.security.SecurityEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 报告数据模型（与英招 Go 版 reportData 对应）。 */
public class ReportData {

    public String period = "";
    public long generatedAt;
    public Summary summary = new Summary();
    public List<ChartItem> charts = new ArrayList<>();
    public List<NodeStat> nodes = new ArrayList<>();
    public List<MwInstance> middleware = new ArrayList<>();
    public List<Finding> findings = new ArrayList<>();
    public Conclusion conclusion = new Conclusion();
    public Comparison comparison;
    public SecuritySection security;
    public ScopeInfo scope = new ScopeInfo();
    public List<SkippedSection> skipped = new ArrayList<>();
    public AssetsSection assets;
    public ContainerSection container;
    public LogsSection logs;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class ReportMeta {
        public String id = "";
        public String type = "";
        public String period = "";
        public long generatedAt;
        public String path = "";
        public String scope = "";
        public List<String> sections;
        public List<String> skipped;
    }

    public static class ScopeInfo {
        public String actor = "";
        public String desc = "";
        public int nodes;
        public List<String> sections = new ArrayList<>();
    }

    public static class SkippedSection {
        public String id = "";
        public String title = "";
        public String reason = "";

        public SkippedSection() {
        }

        public SkippedSection(String id, String title, String reason) {
            this.id = id;
            this.title = title;
            this.reason = reason;
        }
    }

    public static class Summary {
        public int total;
        public int online;
        public int offline;
        public double cpuAvg;
        public double cpuMax;
        public double memAvg;
        public double memMax;
        public double diskAvg;
        public double diskMax;
    }

    public static class LinePoint {
        public long t;
        public double v;

        public LinePoint() {
        }

        public LinePoint(long t, double v) {
            this.t = t;
            this.v = v;
        }
    }

    public static class ChartItem {
        public String title = "";
        public String svg = "";
        public String kind = "";
    }

    public static class HostTrend {
        public String node = "";
        public List<LinePoint> cpu = new ArrayList<>();
        public List<LinePoint> mem = new ArrayList<>();
        public List<LinePoint> disk = new ArrayList<>();

        public HostTrend() {
        }

        public HostTrend(String node, List<LinePoint> cpu, List<LinePoint> mem, List<LinePoint> disk) {
            this.node = node;
            this.cpu = cpu == null ? new ArrayList<>() : cpu;
            this.mem = mem == null ? new ArrayList<>() : mem;
            this.disk = disk == null ? new ArrayList<>() : disk;
        }
    }

    public static class NetIfaceStat {
        public String name = "";
        public double recvMBps;
        public double sentMBps;
        public double dropPps;

        public NetIfaceStat() {
        }

        public NetIfaceStat(String name, double recvMBps, double sentMBps, double dropPps) {
            this.name = name;
            this.recvMBps = recvMBps;
            this.sentMBps = sentMBps;
            this.dropPps = dropPps;
        }
    }

    public static class DiskIOStat {
        public String device = "";
        public double readMBps;
        public double writeMBps;
        public double readIOPS;
        public double writeIOPS;

        public DiskIOStat() {
        }

        public DiskIOStat(String device, double readMBps, double writeMBps, double readIOPS, double writeIOPS) {
            this.device = device;
            this.readMBps = readMBps;
            this.writeMBps = writeMBps;
            this.readIOPS = readIOPS;
            this.writeIOPS = writeIOPS;
        }
    }

    public static class DiskPartStat {
        public String mount = "";
        public String device = "";
        public String fstype = "";
        public double usedPct;
        public double usedGB;
        public double totalGB;

        public DiskPartStat() {
        }

        public DiskPartStat(String mount, String device, String fstype, double usedPct, double usedGB, double totalGB) {
            this.mount = mount;
            this.device = device;
            this.fstype = fstype;
            this.usedPct = usedPct;
            this.usedGB = usedGB;
            this.totalGB = totalGB;
        }
    }

    public static class ProcStat {
        public int pid;
        public String name = "";
        public double cpuPct;
        public double memPct;

        public ProcStat() {
        }

        public ProcStat(int pid, String name, double cpuPct, double memPct) {
            this.pid = pid;
            this.name = name;
            this.cpuPct = cpuPct;
            this.memPct = memPct;
        }
    }

    public static class NodeStat {
        public String name = "";
        public String ip = "";
        public String os = "";
        public String group = "";
        public String status = "";
        public String health = "";
        public double healthScore;
        public double cpuAvg;
        public double cpuMax;
        public double memAvg;
        public double memMax;
        public double diskAvg;
        public double diskMax;
        public double loadAvg;
        public long lastSeen;
        public List<NetIfaceStat> netIfaces = new ArrayList<>();
        public List<DiskIOStat> diskIO = new ArrayList<>();
        public List<DiskPartStat> partitions = new ArrayList<>();
        public List<ProcStat> processes = new ArrayList<>();
    }

    public static class MwInstance {
        public String type = "";
        public String node = "";
        public String instance = "";
        public String role = "";
        public String topology = "";
        public String version = "";
        public boolean up;
        public double connUsed;
        public double connMax;
        public double connPct;
        public double respTime;
        public double memPct;
        public double memUsedMb;
        public double hitRate;
        public double throughput;
        public String extra = "";
        public String status = "";
        public List<LinePoint> trend = new ArrayList<>();
        public Map<String, Double> metrics = new LinkedHashMap<>();
    }

    public static class Finding {
        public String severity = "";
        public String category = "";
        public String resource = "";
        public String title = "";
        public String detail = "";
        public String impact = "";
        public String suggestion = "";
    }

    public static class Conclusion {
        public String rating = "";
        public String ratingClass = "";
        public double score;
        public int totalFindings;
        public Map<String, Integer> severityCounts = new LinkedHashMap<>();
        public List<String> topRisks = new ArrayList<>();
        public String summary = "";
    }

    public static class Comparison {
        public double onlineRate;
        public double prevOnlineRate;
        public double cpuAvg;
        public double prevCpuAvg;
        public double memAvg;
        public double prevMemAvg;
        public double diskMax;
        public double prevDiskMax;
        public double healthScore;
        public double prevHealthScore;
    }

    public static class SecuritySection {
        public boolean hasData;
        public int nodeCount;
        public double avgScore;
        public int lowScoreNodes;
        public int criticalEvents;
        public int warningEvents;
        public int cveCount;
        public List<String> riskNodes = new ArrayList<>();
        public Map<String, Double> lowScores = new LinkedHashMap<>();
        public List<SecurityEvent> events = new ArrayList<>();
    }

    public static class AssetsSection {
        public int total;
        public int missing;
        public int noOwner;
        public int conflict;
        public int ignored;
        public int changes;
        public int changeWindowDays;
        public int linksTotal;
        public int noLinkAssets;
        public List<AssetLinkGroup> linkGroups = new ArrayList<>();
        public AssetInspectInfo inspect;
    }

    public static class AssetLinkGroup {
        public String fromType = "";
        public String kind = "";
        public String toType = "";
        public String source = "";
        public int count;

        public AssetLinkGroup() {
        }

        public AssetLinkGroup(String fromType, String kind, String toType, String source, int count) {
            this.fromType = fromType;
            this.kind = kind;
            this.toType = toType;
            this.source = source;
            this.count = count;
        }
    }

    public static class AssetInspectInfo {
        public long at;
        public String actor = "";
        public int assets;
        public int findings;
        public int baselined;
        public boolean truncated;
        public Map<String, Integer> byLevel = new LinkedHashMap<>();
        public int sampled;
    }

    public static class ContainerSection {
        public String snapshotNote = "";
        public int clustersTotal;
        public int clustersUp;
        public int nodesTotal;
        public int nodesReady;
        public int podsTotal;
        public int podsRunning;
        public int podsPending;
        public int podsFailed;
        public int podsAbnormal;
        public List<ContainerWorkloadStat> workloads = new ArrayList<>();
        public List<ContainerCluster> clusters = new ArrayList<>();
        public Map<String, Integer> assetCounts = new LinkedHashMap<>();
    }

    public static class ContainerCluster {
        public String node = "";
        public String instance = "";
        public String name = "";
        public String version = "";
        public String group = "";
        public boolean up;

        public ContainerCluster() {
        }

        public ContainerCluster(String node, String instance, String name, String version, String group, boolean up) {
            this.node = node;
            this.instance = instance;
            this.name = name;
            this.version = version;
            this.group = group;
            this.up = up;
        }
    }

    public static class ContainerWorkloadStat {
        public String kind = "";
        public int total;
        public int unhealthy;

        public ContainerWorkloadStat() {
        }

        public ContainerWorkloadStat(String kind, int total, int unhealthy) {
            this.kind = kind;
            this.total = total;
            this.unhealthy = unhealthy;
        }
    }

    public static class LogsSection {
        public String backend = "";
        public boolean fullTextIndex;
        public boolean fieldIndex;
        public List<String> notes = new ArrayList<>();
        public int scanBudgetMb;
        public int scanBudgetLines;
        public int sources;
        public int nodes;
        public String oldestDay = "";
        public String newestDay = "";
        public long bytes;
        public boolean truncated;
        public String probeError = "";
        public String storageNote = "";
    }
}
