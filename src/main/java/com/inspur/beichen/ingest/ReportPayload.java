package com.inspur.beichen.ingest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportPayload {
    public String node;
    public String mode;
    public String ip;
    public String os;
    public String arch;
    public String group;
    public String secret;
    public Map<String, String> labels;
    public String version;
    public String binSHA256;
    public HostInfo hostInfo;
    public List<Metric> metrics;
    public List<ProcessStat> processes;
    public List<ListenerStat> listeners;
    public List<FirewallRule> firewallRules;
    public List<GuardRisk> guardRisks;
    public FirewallStatus firewallStatus;
    public List<RedisInstance> redisInstances;
    public List<MySQLInstance> mysqlInstances;
    public List<PostgresInstance> postgresInstances;
    public List<NginxInstance> nginxInstances;
    public List<KafkaInstance> kafkaInstances;
    public List<DockerInstance> dockerInstances;
    public List<DockerEndpoint> dockerEndpoints;
    public List<RocketMQInstance> rocketmqInstances;
    public List<K8sInstance> k8sInstances;
    @JsonProperty("mongoInstances")
    public List<MongoInstance> mongoInstances;
    public List<FastDFSInstance> fastdfsInstances;
    public List<RabbitMQInstance> rabbitmqInstances;
    public List<ElasticsearchInstance> elasticsearchInstances;
    public List<ClickHouseInstance> clickhouseInstances;
    public List<NacosInstance> nacosInstances;
    public List<ZooKeeperInstance> zookeeperInstances;
    public List<NginxAccessStat> nginxAccessStats;
    public List<SecurityEvent> securityEvents;
    public SecurityBaseline securityBaseline;
    public DefenseStatus defenseStatus;
    public DefenseResult defenseResult;
    public List<K8sPod> k8sPods;
    public List<K8sWorkload> k8sWorkloads;
    public List<K8sService> k8sServices;
    public boolean k8sPodsTruncated;
    public boolean k8sWorkloadsTruncated;
    public boolean k8sServicesTruncated;
    public Capabilities capabilities;
    public OpsResult opsResult;
    public long reportAt;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ListenerStat {
        public String protocol;
        public String addr;
        public int port;
        public String state;
        public String process;
        public int pid;
        public String exePath;
        public String family;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FirewallRule {
        public String backend;
        public String chain;
        public int ruleNum;
        public String action;
        public String protocol;
        public String srcAddr;
        public String dstPort;
        public String options;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GuardRisk {
        public String kind;
        public String allowedDir;
        public String exposed;
        public String unit;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FirewallStatus {
        public String node;
        public long updatedAt;
        public String backend;
        public boolean running;
        public boolean enabled;
        public String version;
        public String defaultZone;
        public int activeZones;
        public int ruleCount;
        public boolean supported;
        public String message;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DefenseStatus {
        public String node;
        public boolean supported;
        public boolean installed;
        public boolean running;
        public boolean managedJail;
        public List<String> jails;
        public List<String> bannedIps;
        public String firewallAction;
        public boolean firewallVerified;
        public String message;
        public long updatedAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DefenseResult {
        public String commandId;
        public String state;
        public String message;
        public long updatedAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityEvent {
        public String id;
        public String node;
        public String nodeIp;
        public String category;
        public String severity;
        public String message;
        public Map<String, String> detail;
        public String sourceIp;
        public String sourceLocation;
        public String user;
        public long timestamp;
        public BanInfo banInfo;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BanInfo {
        public String action;
        public String ip;
        public String jail;
        public String failures;
        public String reason;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityBaseline {
        public String node;
        public String nodeIp;
        public String displayName;
        public double score;
        public List<SecurityBaselineItem> items;
        public long checkedAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecurityBaselineItem {
        public String key;
        public String name;
        public boolean pass;
        public String severity;
        public double weight;
        public double score;
        public String detail;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NginxAccessStat {
        public String node;
        public String instance;
        public String group;
        public double periodSec;
        public double requests;
        public double bytes;
        public double avgLatency;
        public Map<String, Double> statusCount;
        public List<NameCount> topUris;
        public List<IPCount> topIps;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NameCount {
        public String name;
        public double count;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class IPCount {
        public String ip;
        public double requests;
        public double bytes;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sPod {
        public String cluster;
        public String namespace;
        public String name;
        public String node;
        public String phase;
        public String status;
        public int ready;
        public int total;
        public int restarts;
        public String image;
        public long startedAt;
        public String ownerKind;
        public String ownerName;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sWorkload {
        public String cluster;
        public String namespace;
        public String kind;
        public String name;
        public int desired;
        public int ready;
        public String image;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sService {
        public String cluster;
        public String namespace;
        public String name;
        public String type;
        public String clusterIP;
        public List<String> backendPods;
        public boolean backendsTruncated;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RedisInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String topology;
        public String group;
        public String replicaOf;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MySQLInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String topology;
        public String group;
        public String clusterName;
        public String replicaOf;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PostgresInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String topology;
        public String group;
        public String replicaOf;
        public String version;
        public String database;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NginxInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class KafkaInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String group;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DockerInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String image;
        public String state;
        public String status;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DockerEndpoint {
        public String node;
        public String name;
        public String addr;
        public String version;
        public boolean reachable;
        public boolean unixSocket;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RocketMQInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String group;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class K8sInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String version;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MongoInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String topology;
        public String group;
        public String clusterName;
        public String version;
        public boolean up;
        public double uptime;
        public double connectionsCurrent;
        public double connectionsAvailable;
        public double memResidentMB;
        public double memVirtualMB;
        public double opInsert;
        public double opQuery;
        public double opUpdate;
        public double opDelete;
        public double opCommand;
        public double dbDataSizeMB;
        public double dbStorageSizeMB;
        public double dbObjects;
        public double dbIndexes;
        public double dbIndexSizeMB;
        public double replState;
        public double replHealth;
        public double replLag;
        public long collectedAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FastDFSInstance {
        public String instance;
        public String name;
        public String node;
        public String role;
        public String group;
        public boolean up;
        public double groupTotal;
        public double storageTotal;
        public double storageOnline;
        public double storageOffline;
        public double totalSpaceMB;
        public double freeSpaceMB;
        public double usedSpaceMB;
        public double trunkFreeMB;
        public double diskReadMB;
        public double diskWriteMB;
        public double netRecvMB;
        public double netSentMB;
        public long collectedAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RabbitMQInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String version;
        public double connections;
        public double queues;
        public double messages;
        public double consumers;
        public double publishers;
        public double memoryBytes;
        public double fdUsed;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ElasticsearchInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String clusterName;
        public String status;
        public String version;
        public double nodes;
        public double dataNodes;
        public double activeShards;
        public double primaryShards;
        public double unassignedShards;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ClickHouseInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String version;
        public double tcpConnections;
        public double httpConnections;
        public double queriesRunning;
        public double mergesRunning;
        public double uptimeSeconds;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NacosInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ZooKeeperInstance {
        public String instance;
        public String name;
        public String node;
        public String group;
        public String role;
        public String version;
        public double avgLatency;
        public double outstandingRequests;
        public double aliveConnections;
        public double znodeCount;
        public double followers;
        public double syncedFollowers;
        public boolean up;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Capabilities {
        public List<String> ops;
        public boolean defense;
        public List<String> logSources;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OpsResult {
        public String commandId;
        public String kind;
        public String state;
        public String message;
        public String output;
        public Map<String, String> data;
        public String json;
        public long at;
        public long durationMs;
    }
}
