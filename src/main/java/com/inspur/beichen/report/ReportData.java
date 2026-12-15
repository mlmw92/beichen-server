package com.inspur.beichen.report;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.inspur.beichen.security.SecurityEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 报告数据模型（与英招 Go 版 reportData 对应）。 */
public class ReportData {

    /** 报告周期描述（如 近24小时）。 */
    public String period = "";
    /** 生成时间戳（毫秒）。 */
    public long generatedAt;
    /** 汇总指标。 */
    public Summary summary = new Summary();
    /** 内联 SVG 图表列表。 */
    public List<ChartItem> charts = new ArrayList<>();
    /** 节点统计列表。 */
    public List<NodeStat> nodes = new ArrayList<>();
    /** 中间件实例统计列表。 */
    public List<MwInstance> middleware = new ArrayList<>();
    /** 发现/风险列表。 */
    public List<Finding> findings = new ArrayList<>();
    /** 总体结论。 */
    public Conclusion conclusion = new Conclusion();
    /** 与上一周期的对比数据。 */
    public Comparison comparison;
    /** 安全章节数据。 */
    public SecuritySection security;
    /** 报告范围信息。 */
    public ScopeInfo scope = new ScopeInfo();
    /** 因权限或配置被跳过的章节。 */
    public List<SkippedSection> skipped = new ArrayList<>();
    /** 资产台账章节数据。 */
    public AssetsSection assets;
    /** 容器章节数据。 */
    public ContainerSection container;
    /** 日志章节数据。 */
    public LogsSection logs;

    /** 报告元数据（历史列表展示用）。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class ReportMeta {
        /** 报告 ID。 */
        public String id = "";
        /** 报告类型。 */
        public String type = "";
        /** 报告周期描述。 */
        public String period = "";
        /** 生成时间戳（毫秒）。 */
        public long generatedAt;
        /** 报告文件路径。 */
        public String path = "";
        /** 资源范围描述。 */
        public String scope = "";
        /** 已生成的章节 ID 列表。 */
        public List<String> sections;
        /** 被跳过的章节 ID 列表。 */
        public List<String> skipped;
    }

    /** 报告范围信息。 */
    public static class ScopeInfo {
        /** 生成者。 */
        public String actor = "";
        /** 范围描述。 */
        public String desc = "";
        /** 可见节点数。 */
        public int nodes;
        /** 已生成章节列表。 */
        public List<String> sections = new ArrayList<>();
    }

    /** 被跳过的章节。 */
    public static class SkippedSection {
        /** 章节 ID。 */
        public String id = "";
        /** 章节标题。 */
        public String title = "";
        /** 跳过原因。 */
        public String reason = "";

        /** 无参构造。 */
        public SkippedSection() {
        }

        /** 构造被跳过章节。 */
        public SkippedSection(String id, String title, String reason) {
            this.id = id;
            this.title = title;
            this.reason = reason;
        }
    }

    /** 报告汇总指标。 */
    public static class Summary {
        /** 节点总数。 */
        public int total;
        /** 在线节点数。 */
        public int online;
        /** 离线节点数。 */
        public int offline;
        /** CPU 平均使用率。 */
        public double cpuAvg;
        /** CPU 峰值使用率。 */
        public double cpuMax;
        /** 内存平均使用率。 */
        public double memAvg;
        /** 内存峰值使用率。 */
        public double memMax;
        /** 磁盘平均使用率。 */
        public double diskAvg;
        /** 磁盘峰值使用率。 */
        public double diskMax;
    }

    /** 折线图数据点。 */
    public static class LinePoint {
        /** 时间戳（毫秒）。 */
        public long t;
        /** 数值。 */
        public double v;

        /** 无参构造。 */
        public LinePoint() {
        }

        /** 构造数据点。 */
        public LinePoint(long t, double v) {
            this.t = t;
            this.v = v;
        }
    }

    /** 图表项。 */
    public static class ChartItem {
        /** 图表标题。 */
        public String title = "";
        /** 内联 SVG 内容。 */
        public String svg = "";
        /** 图表类型（bar/line）。 */
        public String kind = "";
    }

    /** 单节点资源使用趋势。 */
    public static class HostTrend {
        /** 节点名。 */
        public String node = "";
        /** CPU 趋势点。 */
        public List<LinePoint> cpu = new ArrayList<>();
        /** 内存趋势点。 */
        public List<LinePoint> mem = new ArrayList<>();
        /** 磁盘趋势点。 */
        public List<LinePoint> disk = new ArrayList<>();

        /** 无参构造。 */
        public HostTrend() {
        }

        /** 构造趋势数据，null 列表转为空列表。 */
        public HostTrend(String node, List<LinePoint> cpu, List<LinePoint> mem, List<LinePoint> disk) {
            this.node = node;
            this.cpu = cpu == null ? new ArrayList<>() : cpu;
            this.mem = mem == null ? new ArrayList<>() : mem;
            this.disk = disk == null ? new ArrayList<>() : disk;
        }
    }

    /** 网卡统计。 */
    public static class NetIfaceStat {
        /** 网卡名。 */
        public String name = "";
        /** 接收速率（MB/s）。 */
        public double recvMBps;
        /** 发送速率（MB/s）。 */
        public double sentMBps;
        /** 丢包率（包/秒）。 */
        public double dropPps;

        /** 无参构造。 */
        public NetIfaceStat() {
        }

        /** 构造网卡统计。 */
        public NetIfaceStat(String name, double recvMBps, double sentMBps, double dropPps) {
            this.name = name;
            this.recvMBps = recvMBps;
            this.sentMBps = sentMBps;
            this.dropPps = dropPps;
        }
    }

    /** 磁盘 IO 统计。 */
    public static class DiskIOStat {
        /** 设备名。 */
        public String device = "";
        /** 读速率（MB/s）。 */
        public double readMBps;
        /** 写速率（MB/s）。 */
        public double writeMBps;
        /** 读 IOPS。 */
        public double readIOPS;
        /** 写 IOPS。 */
        public double writeIOPS;

        /** 无参构造。 */
        public DiskIOStat() {
        }

        /** 构造磁盘 IO 统计。 */
        public DiskIOStat(String device, double readMBps, double writeMBps, double readIOPS, double writeIOPS) {
            this.device = device;
            this.readMBps = readMBps;
            this.writeMBps = writeMBps;
            this.readIOPS = readIOPS;
            this.writeIOPS = writeIOPS;
        }
    }

    /** 磁盘分区统计。 */
    public static class DiskPartStat {
        /** 挂载点。 */
        public String mount = "";
        /** 设备名。 */
        public String device = "";
        /** 文件系统类型。 */
        public String fstype = "";
        /** 已用百分比。 */
        public double usedPct;
        /** 已用容量（GB）。 */
        public double usedGB;
        /** 总容量（GB）。 */
        public double totalGB;

        /** 无参构造。 */
        public DiskPartStat() {
        }

        /** 构造分区统计。 */
        public DiskPartStat(String mount, String device, String fstype, double usedPct, double usedGB, double totalGB) {
            this.mount = mount;
            this.device = device;
            this.fstype = fstype;
            this.usedPct = usedPct;
            this.usedGB = usedGB;
            this.totalGB = totalGB;
        }
    }

    /** 进程资源占用统计。 */
    public static class ProcStat {
        /** 进程 ID。 */
        public int pid;
        /** 进程名。 */
        public String name = "";
        /** CPU 占用百分比。 */
        public double cpuPct;
        /** 内存占用百分比。 */
        public double memPct;

        /** 无参构造。 */
        public ProcStat() {
        }

        /** 构造进程统计。 */
        public ProcStat(int pid, String name, double cpuPct, double memPct) {
            this.pid = pid;
            this.name = name;
            this.cpuPct = cpuPct;
            this.memPct = memPct;
        }
    }

    /** 单节点统计信息。 */
    public static class NodeStat {
        /** 节点名。 */
        public String name = "";
        /** 节点 IP。 */
        public String ip = "";
        /** 操作系统。 */
        public String os = "";
        /** 所属分组。 */
        public String group = "";
        /** 在线状态。 */
        public String status = "";
        /** 健康状态（healthy/warning/critical）。 */
        public String health = "";
        /** 健康评分。 */
        public double healthScore;
        /** CPU 平均使用率。 */
        public double cpuAvg;
        /** CPU 峰值使用率。 */
        public double cpuMax;
        /** 内存平均使用率。 */
        public double memAvg;
        /** 内存峰值使用率。 */
        public double memMax;
        /** 磁盘平均使用率。 */
        public double diskAvg;
        /** 磁盘峰值使用率。 */
        public double diskMax;
        /** 平均负载。 */
        public double loadAvg;
        /** 最近心跳时间戳。 */
        public long lastSeen;
        /** 网卡统计列表。 */
        public List<NetIfaceStat> netIfaces = new ArrayList<>();
        /** 磁盘 IO 列表。 */
        public List<DiskIOStat> diskIO = new ArrayList<>();
        /** 分区统计列表。 */
        public List<DiskPartStat> partitions = new ArrayList<>();
        /** 高占用进程列表。 */
        public List<ProcStat> processes = new ArrayList<>();
    }

    /** 中间件实例统计。 */
    public static class MwInstance {
        /** 中间件类型。 */
        public String type = "";
        /** 所在节点。 */
        public String node = "";
        /** 实例地址。 */
        public String instance = "";
        /** 角色（主/从等）。 */
        public String role = "";
        /** 拓扑类型。 */
        public String topology = "";
        /** 版本号。 */
        public String version = "";
        /** 是否在线。 */
        public boolean up;
        /** 当前连接数。 */
        public double connUsed;
        /** 最大连接数。 */
        public double connMax;
        /** 连接使用率。 */
        public double connPct;
        /** 响应时间。 */
        public double respTime;
        /** 内存使用率。 */
        public double memPct;
        /** 已用内存（MB）。 */
        public double memUsedMb;
        /** 缓存命中率。 */
        public double hitRate;
        /** 吞吐量。 */
        public double throughput;
        /** 扩展信息文本。 */
        public String extra = "";
        /** 状态文本。 */
        public String status = "";
        /** 趋势点列表。 */
        public List<LinePoint> trend = new ArrayList<>();
        /** 原始指标键值。 */
        public Map<String, Double> metrics = new LinkedHashMap<>();
    }

    /** 报告发现/风险项。 */
    public static class Finding {
        /** 级别。 */
        public String severity = "";
        /** 分类。 */
        public String category = "";
        /** 关联资源。 */
        public String resource = "";
        /** 标题。 */
        public String title = "";
        /** 详情。 */
        public String detail = "";
        /** 影响说明。 */
        public String impact = "";
        /** 处理建议。 */
        public String suggestion = "";
    }

    /** 总体结论。 */
    public static class Conclusion {
        /** 评级文本。 */
        public String rating = "";
        /** 评级样式类名。 */
        public String ratingClass = "";
        /** 综合评分。 */
        public double score;
        /** 发现总数。 */
        public int totalFindings;
        /** 各级别发现数。 */
        public Map<String, Integer> severityCounts = new LinkedHashMap<>();
        /** 主要风险列表。 */
        public List<String> topRisks = new ArrayList<>();
        /** 结论摘要。 */
        public String summary = "";
    }

    /** 与上一周期的指标对比。 */
    public static class Comparison {
        /** 当前在线率。 */
        public double onlineRate;
        /** 上期在线率。 */
        public double prevOnlineRate;
        /** 当前 CPU 平均使用率。 */
        public double cpuAvg;
        /** 上期 CPU 平均使用率。 */
        public double prevCpuAvg;
        /** 当前内存平均使用率。 */
        public double memAvg;
        /** 上期内存平均使用率。 */
        public double prevMemAvg;
        /** 当前磁盘峰值使用率。 */
        public double diskMax;
        /** 上期磁盘峰值使用率。 */
        public double prevDiskMax;
        /** 当前健康评分。 */
        public double healthScore;
        /** 上期健康评分。 */
        public double prevHealthScore;
    }

    /** 安全章节数据。 */
    public static class SecuritySection {
        /** 是否有安全数据。 */
        public boolean hasData;
        /** 覆盖节点数。 */
        public int nodeCount;
        /** 平均安全评分。 */
        public double avgScore;
        /** 低分节点数。 */
        public int lowScoreNodes;
        /** 严重事件数。 */
        public int criticalEvents;
        /** 警告事件数。 */
        public int warningEvents;
        /** CVE 数量。 */
        public int cveCount;
        /** 风险节点列表。 */
        public List<String> riskNodes = new ArrayList<>();
        /** 低分节点及分数。 */
        public Map<String, Double> lowScores = new LinkedHashMap<>();
        /** 安全事件列表。 */
        public List<SecurityEvent> events = new ArrayList<>();
    }

    /** 资产台账章节数据。 */
    public static class AssetsSection {
        /** 资产总数。 */
        public int total;
        /** 关键信息缺失数。 */
        public int missing;
        /** 无负责人数。 */
        public int noOwner;
        /** 冲突数。 */
        public int conflict;
        /** 已忽略数。 */
        public int ignored;
        /** 近期变更数。 */
        public int changes;
        /** 变更统计窗口天数。 */
        public int changeWindowDays;
        /** 关系总数。 */
        public int linksTotal;
        /** 无关系资产数。 */
        public int noLinkAssets;
        /** 关系分组统计。 */
        public List<AssetLinkGroup> linkGroups = new ArrayList<>();
        /** 最近一次台账巡检信息。 */
        public AssetInspectInfo inspect;
    }

    /** 资产关系分组。 */
    public static class AssetLinkGroup {
        /** 源资产类型。 */
        public String fromType = "";
        /** 关系类型。 */
        public String kind = "";
        /** 目标资产类型。 */
        public String toType = "";
        /** 关系来源。 */
        public String source = "";
        /** 关系条数。 */
        public int count;

        /** 无参构造。 */
        public AssetLinkGroup() {
        }

        /** 构造关系分组。 */
        public AssetLinkGroup(String fromType, String kind, String toType, String source, int count) {
            this.fromType = fromType;
            this.kind = kind;
            this.toType = toType;
            this.source = source;
            this.count = count;
        }
    }

    /** 最近一次台账巡检信息。 */
    public static class AssetInspectInfo {
        /** 巡检时间戳。 */
        public long at;
        /** 执行者。 */
        public String actor = "";
        /** 巡检资产数。 */
        public int assets;
        /** 发现数。 */
        public int findings;
        /** 已建基线数。 */
        public int baselined;
        /** 是否被截断。 */
        public boolean truncated;
        /** 各级别发现数。 */
        public Map<String, Integer> byLevel = new LinkedHashMap<>();
        /** 采样数。 */
        public int sampled;
    }

    /** 容器章节数据。 */
    public static class ContainerSection {
        /** 快照说明。 */
        public String snapshotNote = "";
        /** 集群总数。 */
        public int clustersTotal;
        /** 在线集群数。 */
        public int clustersUp;
        /** 节点总数。 */
        public int nodesTotal;
        /** 就绪节点数。 */
        public int nodesReady;
        /** Pod 总数。 */
        public int podsTotal;
        /** 运行中 Pod 数。 */
        public int podsRunning;
        /** 等待中 Pod 数。 */
        public int podsPending;
        /** 失败 Pod 数。 */
        public int podsFailed;
        /** 异常 Pod 数。 */
        public int podsAbnormal;
        /** 工作负载统计列表。 */
        public List<ContainerWorkloadStat> workloads = new ArrayList<>();
        /** 集群列表。 */
        public List<ContainerCluster> clusters = new ArrayList<>();
        /** 各类型资产数量。 */
        public Map<String, Integer> assetCounts = new LinkedHashMap<>();
    }

    /** 容器集群信息。 */
    public static class ContainerCluster {
        /** 所在节点。 */
        public String node = "";
        /** 实例标识。 */
        public String instance = "";
        /** 集群名。 */
        public String name = "";
        /** 版本号。 */
        public String version = "";
        /** 所属分组。 */
        public String group = "";
        /** 是否在线。 */
        public boolean up;

        /** 无参构造。 */
        public ContainerCluster() {
        }

        /** 构造集群信息。 */
        public ContainerCluster(String node, String instance, String name, String version, String group, boolean up) {
            this.node = node;
            this.instance = instance;
            this.name = name;
            this.version = version;
            this.group = group;
            this.up = up;
        }
    }

    /** 工作负载统计。 */
    public static class ContainerWorkloadStat {
        /** 工作负载类型（deployment/statefulset 等）。 */
        public String kind = "";
        /** 总数。 */
        public int total;
        /** 异常数。 */
        public int unhealthy;

        /** 无参构造。 */
        public ContainerWorkloadStat() {
        }

        /** 构造工作负载统计。 */
        public ContainerWorkloadStat(String kind, int total, int unhealthy) {
            this.kind = kind;
            this.total = total;
            this.unhealthy = unhealthy;
        }
    }

    /** 日志章节数据。 */
    public static class LogsSection {
        /** 日志后端名称。 */
        public String backend = "";
        /** 是否启用全文索引。 */
        public boolean fullTextIndex;
        /** 是否启用字段索引。 */
        public boolean fieldIndex;
        /** 提示说明列表。 */
        public List<String> notes = new ArrayList<>();
        /** 扫描预算（MB）。 */
        public int scanBudgetMb;
        /** 扫描预算（行数）。 */
        public int scanBudgetLines;
        /** 日志来源数。 */
        public int sources;
        /** 覆盖节点数。 */
        public int nodes;
        /** 最早日志日期。 */
        public String oldestDay = "";
        /** 最新日志日期。 */
        public String newestDay = "";
        /** 日志总字节数。 */
        public long bytes;
        /** 是否被截断。 */
        public boolean truncated;
        /** 探测错误信息。 */
        public String probeError = "";
        /** 存储说明。 */
        public String storageNote = "";
    }
}
