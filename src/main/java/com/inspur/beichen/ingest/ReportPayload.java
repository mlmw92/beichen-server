package com.inspur.beichen.ingest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Agent 全量上报报文：节点标识与基础信息、主机/进程/监听/防火墙、各类中间件实例、
 * 容器与 K8s 资源、安全事件与基线、运维结果与能力声明。未知字段忽略以兼容新旧 Agent。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportPayload {
    /** 节点主机名（必填）。 */
    public String node;
    /** 节点模式：host/edge/hub。 */
    public String mode;
    /** 节点 IP。 */
    public String ip;
    /** 操作系统。 */
    public String os;
    /** CPU 架构。 */
    public String arch;
    /** 所属分组。 */
    public String group;
    /** 上报密钥（兼容旧版，服务端以请求头 X-Agent-Secret 校验为准）。 */
    public String secret;
    /** 自定义标签。 */
    public Map<String, String> labels;
    /** Agent 版本。 */
    public String version;
    /** Agent 二进制 SHA-256，用于升级完成判定。 */
    public String binSHA256;
    /** 主机基础信息。 */
    public HostInfo hostInfo;
    /** 原始指标样本。 */
    public List<Metric> metrics;
    /** 进程快照。 */
    public List<ProcessStat> processes;
    /** 监听端口快照。 */
    public List<ListenerStat> listeners;
    /** 防火墙规则快照。 */
    public List<FirewallRule> firewallRules;
    /** 护栏风险项。 */
    public List<GuardRisk> guardRisks;
    /** 防火墙状态。 */
    public FirewallStatus firewallStatus;
    /** Redis 实例列表。 */
    public List<RedisInstance> redisInstances;
    /** MySQL 实例列表。 */
    public List<MySQLInstance> mysqlInstances;
    /** PostgreSQL 实例列表。 */
    public List<PostgresInstance> postgresInstances;
    /** Nginx 实例列表。 */
    public List<NginxInstance> nginxInstances;
    /** Kafka 实例列表。 */
    public List<KafkaInstance> kafkaInstances;
    /** Docker 容器实例列表。 */
    public List<DockerInstance> dockerInstances;
    /** Docker 端点列表。 */
    public List<DockerEndpoint> dockerEndpoints;
    /** RocketMQ 实例列表。 */
    public List<RocketMQInstance> rocketmqInstances;
    /** Kubernetes 集群实例列表。 */
    public List<K8sInstance> k8sInstances;
    /** MongoDB 实例列表（兼容 mongoInstances 字段名）。 */
    @JsonProperty("mongoInstances")
    public List<MongoInstance> mongoInstances;
    /** FastDFS 实例列表。 */
    public List<FastDFSInstance> fastdfsInstances;
    /** RabbitMQ 实例列表。 */
    public List<RabbitMQInstance> rabbitmqInstances;
    /** Elasticsearch 实例列表。 */
    public List<ElasticsearchInstance> elasticsearchInstances;
    /** ClickHouse 实例列表。 */
    public List<ClickHouseInstance> clickhouseInstances;
    /** Nacos 实例列表。 */
    public List<NacosInstance> nacosInstances;
    /** ZooKeeper 实例列表。 */
    public List<ZooKeeperInstance> zookeeperInstances;
    /** Nginx 访问日志统计。 */
    public List<NginxAccessStat> nginxAccessStats;
    /** 安全事件列表。 */
    public List<SecurityEvent> securityEvents;
    /** 安全基线检查结果。 */
    public SecurityBaseline securityBaseline;
    /** 防护（fail2ban/防火墙）状态。 */
    public DefenseStatus defenseStatus;
    /** 防护任务执行结果。 */
    public DefenseResult defenseResult;
    /** K8s Pod 快照。 */
    public List<K8sPod> k8sPods;
    /** K8s 工作负载快照。 */
    public List<K8sWorkload> k8sWorkloads;
    /** K8s Service 快照。 */
    public List<K8sService> k8sServices;
    /** K8s Pod 列表是否被截断。 */
    public boolean k8sPodsTruncated;
    /** K8s 工作负载列表是否被截断。 */
    public boolean k8sWorkloadsTruncated;
    /** K8s Service 列表是否被截断。 */
    public boolean k8sServicesTruncated;
    /** Agent 能力声明。 */
    public Capabilities capabilities;
    /** 运维任务执行结果。 */
    public OpsResult opsResult;
    /** 上报时间（毫秒时间戳）。 */
    public long reportAt;

    /** 监听端口快照项。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ListenerStat {
        /** 协议（tcp/udp）。 */
        public String protocol;
        /** 监听地址。 */
        public String addr;
        /** 端口。 */
        public int port;
        /** 套接字状态。 */
        public String state;
        /** 进程名。 */
        public String process;
        /** 进程 ID。 */
        public int pid;
        /** 可执行文件路径。 */
        public String exePath;
        /** 地址族（ipv4/ipv6）。 */
        public String family;
    }

    /** 防火墙规则项。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FirewallRule {
        /** 防火墙后端（iptables/firewalld/ufw）。 */
        public String backend;
        /** 链名。 */
        public String chain;
        /** 规则序号。 */
        public int ruleNum;
        /** 动作（ACCEPT/DROP/REJECT）。 */
        public String action;
        /** 协议。 */
        public String protocol;
        /** 源地址。 */
        public String srcAddr;
        /** 目标端口。 */
        public String dstPort;
        /** 其余选项。 */
        public String options;
    }

    /** 护栏风险项（配置面暴露情况）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GuardRisk {
        /** 风险类型。 */
        public String kind;
        /** 允许目录。 */
        public String allowedDir;
        /** 暴露情况。 */
        public String exposed;
        /** 所属单元。 */
        public String unit;
    }

    /** 防火墙状态。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FirewallStatus {
        /** 节点名。 */
        public String node;
        /** 采集时间。 */
        public long updatedAt;
        /** 防火墙后端。 */
        public String backend;
        /** 是否运行中。 */
        public boolean running;
        /** 是否开机启用。 */
        public boolean enabled;
        /** 版本。 */
        public String version;
        /** 默认 zone。 */
        public String defaultZone;
        /** 活跃 zone 数。 */
        public int activeZones;
        /** 规则数。 */
        public int ruleCount;
        /** 是否受支持。 */
        public boolean supported;
        /** 状态说明。 */
        public String message;
    }

    /** 防护状态（fail2ban 与防火墙联动）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DefenseStatus {
        /** 节点名。 */
        public String node;
        /** 是否支持防护。 */
        public boolean supported;
        /** 是否已安装。 */
        public boolean installed;
        /** 是否运行中。 */
        public boolean running;
        /** 是否托管 jail。 */
        public boolean managedJail;
        /** jail 列表。 */
        public List<String> jails;
        /** 封禁 IP 列表。 */
        public List<String> bannedIps;
        /** 防火墙动作。 */
        public String firewallAction;
        /** 防火墙是否校验通过。 */
        public boolean firewallVerified;
        /** 状态说明。 */
        public String message;
        /** 更新时间。 */
        public long updatedAt;
    }

    /** 防护任务执行结果。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DefenseResult {
        /** 指令 ID。 */
        public String commandId;
        /** 执行状态。 */
        public String state;
        /** 结果说明。 */
        public String message;
        /** 更新时间。 */
        public long updatedAt;
    }

    /** Agent 上报的安全事件。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityEvent {
        /** 事件 ID。 */
        public String id;
        /** 节点名。 */
        public String node;
        /** 节点 IP。 */
        public String nodeIp;
        /** 事件分类。 */
        public String category;
        /** 严重级别。 */
        public String severity;
        /** 事件描述。 */
        public String message;
        /** 扩展详情。 */
        public Map<String, String> detail;
        /** 来源 IP。 */
        public String sourceIp;
        /** 来源地理位置。 */
        public String sourceLocation;
        /** 关联用户。 */
        public String user;
        /** 事件时间（毫秒）。 */
        public long timestamp;
        /** 封禁信息。 */
        public BanInfo banInfo;
    }

    /** 安全事件关联的封禁信息。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BanInfo {
        /** 动作。 */
        public String action;
        /** 被封禁 IP。 */
        public String ip;
        /** 所属 jail。 */
        public String jail;
        /** 失败次数。 */
        public String failures;
        /** 封禁原因。 */
        public String reason;
    }

    /** 安全基线检查结果。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityBaseline {
        /** 节点名。 */
        public String node;
        /** 节点 IP。 */
        public String nodeIp;
        /** 显示名。 */
        public String displayName;
        /** 总分。 */
        public double score;
        /** 检查项列表。 */
        public List<SecurityBaselineItem> items;
        /** 检查时间。 */
        public long checkedAt;
    }

    /** 安全基线单项检查结果。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityBaselineItem {
        /** 检查项 key。 */
        public String key;
        /** 检查项名称。 */
        public String name;
        /** 是否通过。 */
        public boolean pass;
        /** 严重级别。 */
        public String severity;
        /** 权重。 */
        public double weight;
        /** 得分。 */
        public double score;
        /** 详情。 */
        public String detail;
    }

    /** Nginx 访问日志聚合统计。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NginxAccessStat {
        /** 节点名。 */
        public String node;
        /** 实例标识。 */
        public String instance;
        /** 分组。 */
        public String group;
        /** 统计周期（秒）。 */
        public double periodSec;
        /** 请求数。 */
        public double requests;
        /** 响应字节数。 */
        public double bytes;
        /** 平均延迟（毫秒）。 */
        public double avgLatency;
        /** 按状态码计数。 */
        public Map<String, Double> statusCount;
        /** 热点 URI。 */
        public List<NameCount> topUris;
        /** 热点来源 IP。 */
        public List<IPCount> topIps;
    }

    /** 名称与计数项。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NameCount {
        /** 名称。 */
        public String name;
        /** 计数。 */
        public double count;
    }

    /** IP 访问统计项。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class IPCount {
        /** 客户端 IP。 */
        public String ip;
        /** 请求数。 */
        public double requests;
        /** 字节数。 */
        public double bytes;
    }

    /** K8s Pod 快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sPod {
        /** 集群名。 */
        public String cluster;
        /** 命名空间。 */
        public String namespace;
        /** Pod 名。 */
        public String name;
        /** 所在节点。 */
        public String node;
        /** 阶段（Running/Pending 等）。 */
        public String phase;
        /** 状态描述。 */
        public String status;
        /** 就绪容器数。 */
        public int ready;
        /** 容器总数。 */
        public int total;
        /** 重启次数。 */
        public int restarts;
        /** 镜像。 */
        public String image;
        /** 启动时间。 */
        public long startedAt;
        /** 所属控制器类型。 */
        public String ownerKind;
        /** 所属控制器名称。 */
        public String ownerName;
    }

    /** K8s 工作负载快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sWorkload {
        /** 集群名。 */
        public String cluster;
        /** 命名空间。 */
        public String namespace;
        /** 类型（Deployment/StatefulSet/DaemonSet）。 */
        public String kind;
        /** 名称。 */
        public String name;
        /** 期望副本数。 */
        public int desired;
        /** 就绪副本数。 */
        public int ready;
        /** 镜像。 */
        public String image;
    }

    /** K8s Service 快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sService {
        /** 集群名。 */
        public String cluster;
        /** 命名空间。 */
        public String namespace;
        /** Service 名。 */
        public String name;
        /** Service 类型。 */
        public String type;
        /** ClusterIP。 */
        public String clusterIP;
        /** 后端 Pod 列表。 */
        public List<String> backendPods;
        /** 后端列表是否被截断。 */
        public boolean backendsTruncated;
    }

    /** Redis 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RedisInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色（master/slave/sentinel）。 */
        public String role;
        /** 拓扑类型。 */
        public String topology;
        /** 分组。 */
        public String group;
        /** 主库地址。 */
        public String replicaOf;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** MySQL 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MySQLInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 拓扑类型。 */
        public String topology;
        /** 分组。 */
        public String group;
        /** 集群名。 */
        public String clusterName;
        /** 主库地址。 */
        public String replicaOf;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** PostgreSQL 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PostgresInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 拓扑类型。 */
        public String topology;
        /** 分组。 */
        public String group;
        /** 主库地址。 */
        public String replicaOf;
        /** 版本。 */
        public String version;
        /** 数据库名。 */
        public String database;
        /** 是否存活。 */
        public boolean up;
    }

    /** Nginx 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NginxInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** Kafka 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class KafkaInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** Docker 容器实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DockerInstance {
        /** 实例标识。 */
        public String instance;
        /** 容器名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 镜像。 */
        public String image;
        /** 状态（running/exited 等）。 */
        public String state;
        /** 状态描述。 */
        public String status;
        /** 是否运行中。 */
        public boolean up;
    }

    /** Docker 端点快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DockerEndpoint {
        /** 所属节点。 */
        public String node;
        /** 端点名。 */
        public String name;
        /** 地址。 */
        public String addr;
        /** Docker 版本。 */
        public String version;
        /** 是否可达。 */
        public boolean reachable;
        /** 是否为 Unix Socket。 */
        public boolean unixSocket;
    }

    /** RocketMQ 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RocketMQInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** Kubernetes 集群实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sInstance {
        /** 实例标识。 */
        public String instance;
        /** 集群名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
    }

    /** MongoDB 实例快照（含连接、内存、操作计数、副本与数据库统计）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MongoInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 拓扑类型。 */
        public String topology;
        /** 分组。 */
        public String group;
        /** 副本集/集群名。 */
        public String clusterName;
        /** 版本。 */
        public String version;
        /** 是否存活。 */
        public boolean up;
        /** 运行时长（秒）。 */
        public double uptime;
        /** 当前连接数。 */
        public double connectionsCurrent;
        /** 可用连接数。 */
        public double connectionsAvailable;
        /** 常驻内存（MB）。 */
        public double memResidentMB;
        /** 虚拟内存（MB）。 */
        public double memVirtualMB;
        /** insert 操作数。 */
        public double opInsert;
        /** query 操作数。 */
        public double opQuery;
        /** update 操作数。 */
        public double opUpdate;
        /** delete 操作数。 */
        public double opDelete;
        /** command 操作数。 */
        public double opCommand;
        /** 数据库数据大小（MB）。 */
        public double dbDataSizeMB;
        /** 数据库存储大小（MB）。 */
        public double dbStorageSizeMB;
        /** 数据库对象数。 */
        public double dbObjects;
        /** 数据库索引数。 */
        public double dbIndexes;
        /** 数据库索引大小（MB）。 */
        public double dbIndexSizeMB;
        /** 副本角色状态。 */
        public double replState;
        /** 副本健康度。 */
        public double replHealth;
        /** 副本延迟（秒）。 */
        public double replLag;
        /** 采集时间。 */
        public long collectedAt;
    }

    /** FastDFS 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FastDFSInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 角色。 */
        public String role;
        /** 分组。 */
        public String group;
        /** 是否存活。 */
        public boolean up;
        /** Group 数。 */
        public double groupTotal;
        /** Storage 总数。 */
        public double storageTotal;
        /** 在线 Storage 数。 */
        public double storageOnline;
        /** 离线 Storage 数。 */
        public double storageOffline;
        /** 总空间（MB）。 */
        public double totalSpaceMB;
        /** 空闲空间（MB）。 */
        public double freeSpaceMB;
        /** 已用空间（MB）。 */
        public double usedSpaceMB;
        /** Trunk 空闲空间（MB）。 */
        public double trunkFreeMB;
        /** 磁盘读（MB）。 */
        public double diskReadMB;
        /** 磁盘写（MB）。 */
        public double diskWriteMB;
        /** 网络接收（MB）。 */
        public double netRecvMB;
        /** 网络发送（MB）。 */
        public double netSentMB;
        /** 采集时间。 */
        public long collectedAt;
    }

    /** RabbitMQ 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RabbitMQInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** 连接数。 */
        public double connections;
        /** 队列数。 */
        public double queues;
        /** 消息积压数。 */
        public double messages;
        /** 消费者数。 */
        public double consumers;
        /** 生产者数。 */
        public double publishers;
        /** 进程内存（字节）。 */
        public double memoryBytes;
        /** 已用文件描述符。 */
        public double fdUsed;
        /** 是否存活。 */
        public boolean up;
    }

    /** Elasticsearch 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ElasticsearchInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 集群名。 */
        public String clusterName;
        /** 集群健康状态（green/yellow/red）。 */
        public String status;
        /** 版本。 */
        public String version;
        /** 节点数。 */
        public double nodes;
        /** 数据节点数。 */
        public double dataNodes;
        /** 活跃分片数。 */
        public double activeShards;
        /** 主分片数。 */
        public double primaryShards;
        /** 未分配分片数。 */
        public double unassignedShards;
        /** 是否存活。 */
        public boolean up;
    }

    /** ClickHouse 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ClickHouseInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 版本。 */
        public String version;
        /** TCP 连接数。 */
        public double tcpConnections;
        /** HTTP 连接数。 */
        public double httpConnections;
        /** 运行中查询数。 */
        public double queriesRunning;
        /** 运行中合并数。 */
        public double mergesRunning;
        /** 运行时长（秒）。 */
        public double uptimeSeconds;
        /** 是否存活。 */
        public boolean up;
    }

    /** Nacos 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NacosInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 是否存活。 */
        public boolean up;
    }

    /** ZooKeeper 实例快照。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ZooKeeperInstance {
        /** 实例地址。 */
        public String instance;
        /** 实例别名。 */
        public String name;
        /** 所属节点。 */
        public String node;
        /** 分组。 */
        public String group;
        /** 角色（leader/follower）。 */
        public String role;
        /** 版本。 */
        public String version;
        /** 平均延迟（毫秒）。 */
        public double avgLatency;
        /** 排队请求数。 */
        public double outstandingRequests;
        /** 活跃连接数。 */
        public double aliveConnections;
        /** Znode 数。 */
        public double znodeCount;
        /** Follower 数。 */
        public double followers;
        /** 已同步 Follower 数。 */
        public double syncedFollowers;
        /** 是否存活。 */
        public boolean up;
    }

    /** Agent 能力声明：支持的运维动作、是否支持防护、日志来源。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Capabilities {
        /** 支持的运维动作列表。 */
        public List<String> ops;
        /** 是否支持防护指令。 */
        public boolean defense;
        /** 可采集的日志来源列表。 */
        public List<String> logSources;
    }

    /** 运维任务执行结果。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OpsResult {
        /** 指令 ID。 */
        public String commandId;
        /** 动作类型。 */
        public String kind;
        /** 执行状态。 */
        public String state;
        /** 结果消息。 */
        public String message;
        /** 文本输出。 */
        public String output;
        /** 结构化键值数据。 */
        public Map<String, String> data;
        /** JSON 输出。 */
        public String json;
        /** 完成时间。 */
        public long at;
        /** 耗时（毫秒）。 */
        public long durationMs;
    }
}
