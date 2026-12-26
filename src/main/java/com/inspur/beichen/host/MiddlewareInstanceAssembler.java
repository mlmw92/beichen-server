package com.inspur.beichen.host;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.alert.ClusterFault;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;

import java.time.Duration;
import java.util.*;

/**
 * 中间件实例指标组装器：把节点上报的实例快照元信息与 VictoriaMetrics 最新指标合并为前端契约。
 *
 * <p>背景：Agent 上报的 Redis/MySQL/Postgres/Nginx/Kafka/Docker/RocketMQ 实例结构体只携带元数据与 up，
 * 性能指标经时序库上报；RabbitMQ/ES/ClickHouse/MongoDB/FastDFS/ZK 虽在快照里附带扁平指标，
 * 但前端 {@code LightCollectorTab} 只认 {@code metrics: [{key,label,value,unit}]} 数组（键名带指标前缀）。</p>
 *
 * <p>因此这里按类型分别输出：</p>
 * <ul>
 *   <li>Redis / MySQL / Docker：实例上的扁平字段（usedMemory、queriesPerSec、cpuPercent 等），MySQL 另产出 clusters 健康摘要；</li>
 *   <li>其余 11 类：实例上的 metrics 数组（与前端各类型 spec.js 的列/KPI 键一致，空间/内存类按 MB 换算）；</li>
 *   <li>存活状态：以时序库 up 指标最新样本覆盖快照 up（避免旧标签序列 up=0 误判），Agent 离线且无时序样本时强制离线。</li>
 * </ul>
 */
public class MiddlewareInstanceAssembler {

    /** GR 元数据回看窗口（毫秒），与告警引擎 FRESH_SAMPLE_WINDOW_MS 保持一致。 */
    private static final long FRESH_SAMPLE_WINDOW_MS = 90_000L;

    /** 字节转 MB 系数。 */
    private static final double TO_MB = 1.0 / 1024.0 / 1024.0;

    /** 普通（非组级聚合）Redis 扁平指标映射：指标名 -> 实例字段名。 */
    private static final Map<String, String> REDIS_FIELDS = new LinkedHashMap<>();

    /** Redis 集群组级指标映射：指标名 -> 实例字段名（按 node|group 取最新样本回填组内所有 cluster 实例）。 */
    private static final Map<String, String> REDIS_CLUSTER_FIELDS = new LinkedHashMap<>();

    /** MySQL 扁平指标映射：指标名 -> 实例字段名。 */
    private static final Map<String, String> MYSQL_FIELDS = new LinkedHashMap<>();

    /** Docker 容器扁平指标映射：指标名 -> 容器字段名。 */
    private static final Map<String, String> DOCKER_FIELDS = new LinkedHashMap<>();

    /** 以 metrics 数组输出的类型 -> 指标定义列表（顺序即详情网格顺序）。 */
    private static final Map<String, List<MetricDef>> GENERIC_METRICS = new LinkedHashMap<>();

    /** 需要额外把某指标投影到顶层 uptime 字段的类型 -> 指标名。 */
    private static final Map<String, String> UPTIME_METRICS = new LinkedHashMap<>();

    static {
        REDIS_FIELDS.put("redis_connected_clients", "clients");
        REDIS_FIELDS.put("redis_blocked_clients", "blocked");
        REDIS_FIELDS.put("redis_used_memory", "usedMemory");
        REDIS_FIELDS.put("redis_maxmemory", "maxMemory");
        REDIS_FIELDS.put("redis_used_memory_percent", "memPercent");
        REDIS_FIELDS.put("redis_memory_fragmentation_ratio", "fragmentation");
        REDIS_FIELDS.put("redis_ops_per_sec", "ops");
        REDIS_FIELDS.put("redis_uptime_in_seconds", "uptime");
        REDIS_FIELDS.put("redis_hit_rate", "hitRate");
        REDIS_FIELDS.put("redis_keys", "keys");
        REDIS_FIELDS.put("redis_evicted_keys", "evicted");
        REDIS_FIELDS.put("redis_expired_keys", "expired");
        REDIS_FIELDS.put("redis_rejected_connections", "rejected");
        REDIS_FIELDS.put("redis_connected_slaves", "connectedSlaves");
        REDIS_FIELDS.put("redis_replication_offset", "replicationOffset");
        REDIS_FIELDS.put("redis_replication_lag", "replicationLag");
        REDIS_FIELDS.put("redis_sentinel_masters", "sentinelMasters");
        REDIS_FIELDS.put("redis_sentinel_slaves", "sentinelSlaves");
        REDIS_FIELDS.put("redis_sentinel_sentinels", "sentinelSentinels");
        REDIS_FIELDS.put("redis_sentinel_tilt", "sentinelTilt");

        REDIS_CLUSTER_FIELDS.put("redis_cluster_state", "clusterState");
        REDIS_CLUSTER_FIELDS.put("redis_cluster_slots_assigned", "clusterSlotsAssigned");
        REDIS_CLUSTER_FIELDS.put("redis_cluster_slots_ok", "clusterSlotsOk");
        REDIS_CLUSTER_FIELDS.put("redis_cluster_slots_fail", "clusterSlotsFail");
        REDIS_CLUSTER_FIELDS.put("redis_cluster_known_nodes", "clusterKnownNodes");
        REDIS_CLUSTER_FIELDS.put("redis_cluster_size", "clusterSize");

        MYSQL_FIELDS.put("mysql_threads_connected", "threadsConnected");
        MYSQL_FIELDS.put("mysql_threads_running", "threadsRunning");
        MYSQL_FIELDS.put("mysql_max_connections", "maxConnections");
        MYSQL_FIELDS.put("mysql_queries_per_sec", "queriesPerSec");
        MYSQL_FIELDS.put("mysql_slow_queries", "slowQueries");
        MYSQL_FIELDS.put("mysql_innodb_buffer_pool_hit_rate", "bufferPoolHitRate");
        MYSQL_FIELDS.put("mysql_innodb_row_lock_waits", "rowLockWaits");
        MYSQL_FIELDS.put("mysql_innodb_deadlocks", "deadlocks");
        MYSQL_FIELDS.put("mysql_seconds_behind_master", "secondsBehindMaster");
        MYSQL_FIELDS.put("mysql_com_commit", "comCommit");
        MYSQL_FIELDS.put("mysql_com_rollback", "comRollback");
        MYSQL_FIELDS.put("mysql_bytes_received", "bytesReceived");
        MYSQL_FIELDS.put("mysql_bytes_sent", "bytesSent");
        MYSQL_FIELDS.put("mysql_uptime", "uptime");

        DOCKER_FIELDS.put("docker_container_cpu_percent", "cpuPercent");
        DOCKER_FIELDS.put("docker_container_mem_usage_bytes", "memUsage");
        DOCKER_FIELDS.put("docker_container_mem_limit_bytes", "memLimit");
        DOCKER_FIELDS.put("docker_container_mem_percent", "memPercent");
        DOCKER_FIELDS.put("docker_container_net_rx_bytes", "netRx");
        DOCKER_FIELDS.put("docker_container_net_tx_bytes", "netTx");
        DOCKER_FIELDS.put("docker_container_disk_read_bytes", "diskRead");
        DOCKER_FIELDS.put("docker_container_disk_write_bytes", "diskWrite");
        DOCKER_FIELDS.put("docker_container_pids_current", "pidsCurrent");

        GENERIC_METRICS.put("postgres", List.of(
                def("postgres_numbackends", "连接数"),
                def("postgres_max_connections", "最大连接数"),
                def("postgres_cache_hit_ratio", "缓存命中率", "%"),
                def("postgres_xact_commit", "事务提交"),
                def("postgres_xact_rollback", "事务回滚"),
                def("postgres_deadlocks", "死锁数"),
                def("postgres_replication_lag_bytes", "复制延迟", "B"),
                def("postgres_database_size_bytes", "数据库大小", "B")));
        UPTIME_METRICS.put("postgres", "postgres_uptime_seconds");

        GENERIC_METRICS.put("nginx", List.of(
                def("nginx_active_connections", "活动连接"),
                def("nginx_accepts", "已接收"),
                def("nginx_handled", "已处理"),
                def("nginx_requests", "总请求"),
                def("nginx_reading", "读取"),
                def("nginx_writing", "写入"),
                def("nginx_waiting", "等待"),
                def("nginx_connection_drop_rate", "连接丢弃率"),
                def("nginx_access_requests_rate", "请求速率", "次/s")));

        GENERIC_METRICS.put("kafka", List.of(
                def("kafka_broker_count", "Broker 数"),
                def("kafka_topic_count", "Topic 数"),
                def("kafka_partition_count", "分区数"),
                def("kafka_under_replicated_partitions", "欠副本分区"),
                def("kafka_offline_partitions", "离线分区"),
                def("kafka_consumer_group_count", "消费组"),
                def("kafka_consumer_lag", "消费延迟"),
                def("kafka_consumer_lag_max", "最大消费延迟"),
                def("kafka_active_controller_count", "Controller 数")));

        GENERIC_METRICS.put("rocketmq", List.of(
                def("rocketmq_broker_count", "Broker 数"),
                def("rocketmq_topic_count", "Topic 数"),
                def("rocketmq_consumer_group_count", "消费组"),
                def("rocketmq_consumer_lag", "消费延迟"),
                def("rocketmq_producer_tps", "生产 TPS"),
                def("rocketmq_consumer_tps", "消费 TPS"),
                def("rocketmq_broker_tps", "Broker TPS"),
                def("rocketmq_message_accumulation", "消息积压")));
        UPTIME_METRICS.put("rocketmq", "rocketmq_uptime_seconds");

        GENERIC_METRICS.put("mongodb", List.of(
                def("mongodb_connections_current", "连接数"),
                def("mongodb_connections_available", "可用连接"),
                def("mongodb_mem_resident_bytes", "常驻内存", "MB", TO_MB),
                def("mongodb_mem_virtual_bytes", "虚拟内存", "MB", TO_MB),
                def("mongodb_opcounters_insert", "插入次数"),
                def("mongodb_opcounters_query", "查询次数"),
                def("mongodb_opcounters_update", "更新次数"),
                def("mongodb_opcounters_delete", "删除次数"),
                def("mongodb_opcounters_command", "命令次数"),
                def("mongodb_db_dataSize_bytes", "数据大小", "MB", TO_MB),
                def("mongodb_db_storageSize_bytes", "存储大小", "MB", TO_MB),
                def("mongodb_db_indexSize_bytes", "索引大小", "MB", TO_MB),
                def("mongodb_db_objects", "文档数"),
                def("mongodb_db_indexes", "索引数"),
                def("mongodb_repl_state", "副本状态"),
                def("mongodb_repl_health", "副本健康"),
                def("mongodb_repl_lag", "复制延迟", "s")));
        UPTIME_METRICS.put("mongodb", "mongodb_uptime_seconds");

        GENERIC_METRICS.put("fastdfs", List.of(
                def("fastdfs_group_count", "Group总数"),
                def("fastdfs_storage_count", "Storage总数"),
                def("fastdfs_storage_online_count", "在线Storage"),
                def("fastdfs_storage_offline_count", "离线Storage"),
                def("fastdfs_total_space", "总空间", "MB", TO_MB),
                def("fastdfs_free_space", "空闲空间", "MB", TO_MB),
                def("fastdfs_used_space", "已用空间", "MB", TO_MB),
                def("fastdfs_trunk_free_space", "Trunk空闲", "MB", TO_MB),
                def("fastdfs_disk_read_bytes", "磁盘读", "MB", TO_MB),
                def("fastdfs_disk_write_bytes", "磁盘写", "MB", TO_MB),
                def("fastdfs_net_recv_bytes", "网络接收", "MB", TO_MB),
                def("fastdfs_net_sent_bytes", "网络发送", "MB", TO_MB)));

        GENERIC_METRICS.put("rabbitmq", List.of(
                def("rabbitmq_connections", "连接数"),
                def("rabbitmq_queues", "队列数"),
                def("rabbitmq_queue_messages", "消息总数"),
                def("rabbitmq_consumers", "消费者数"),
                def("rabbitmq_publishers", "发布者数"),
                def("rabbitmq_process_memory_bytes", "进程内存", "B"),
                def("rabbitmq_fd_used", "FD 已用")));

        GENERIC_METRICS.put("elasticsearch", List.of(
                def("es_cluster_status", "集群状态(0绿/1黄/2红)"),
                def("es_nodes", "节点数"),
                def("es_data_nodes", "数据节点"),
                def("es_active_shards", "活跃分片"),
                def("es_unassigned_shards", "未分配分片")));

        GENERIC_METRICS.put("clickhouse", List.of(
                def("clickhouse_tcp_connections", "TCP连接"),
                def("clickhouse_http_connections", "HTTP连接"),
                def("clickhouse_queries_running", "运行中查询"),
                def("clickhouse_merges_running", "合并数"),
                def("clickhouse_uptime_seconds", "运行时长(s)")));

        GENERIC_METRICS.put("nacos", List.of(
                def("nacos_long_connection", "长连接"),
                def("nacos_naming_service_count", "服务数"),
                def("nacos_config_count", "配置数"),
                def("nacos_subscriber_count", "订阅者"),
                def("nacos_jvm_heap_used_percent", "JVM 堆(%)", "%")));

        GENERIC_METRICS.put("zookeeper", List.of(
                def("zookeeper_avg_latency", "平均延迟(ms)", "ms"),
                def("zookeeper_outstanding_requests", "未处理请求"),
                def("zookeeper_alive_connections", "活跃连接"),
                def("zookeeper_znode_count", "Znode 数"),
                def("zookeeper_followers", "Follower 数"),
                def("zookeeper_synced_followers", "已同步 Follower")));
    }

    /** 节点注册表：用于查询节点 IP、在线状态与可见节点范围。 */
    private final NodeRegistry nodes;
    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 快照对象转 Map 的序列化器。 */
    private final ObjectMapper om = new ObjectMapper();

    /** 创建组装器，接收节点注册表与时序库客户端。 */
    public MiddlewareInstanceAssembler(NodeRegistry nodes, VmQueryClient vm) {
        this.nodes = nodes;
        this.vm = vm;
    }

    /** 快照实例来源项：所属采集节点（提供默认 node 名与 IP 兜底）与快照字段 Map。 */
    public record HostSnapshot(Node host, Map<String, Object> fields) {
    }

    /** 单个指标定义：指标名、展示名、单位、换算系数（默认 1.0）。 */
    private record MetricDef(String metric, String label, String unit, double scale) {
    }

    /** 无单位指标定义。 */
    private static MetricDef def(String metric, String label) {
        return new MetricDef(metric, label, "", 1.0);
    }

    /** 带单位指标定义（系数 1.0）。 */
    private static MetricDef def(String metric, String label, String unit) {
        return new MetricDef(metric, label, unit, 1.0);
    }

    /** 带单位与换算系数的指标定义。 */
    private static MetricDef def(String metric, String label, String unit, double scale) {
        return new MetricDef(metric, label, unit, scale);
    }

    /** 把快照 POJO 转为可变 Map（去除 null 字段，避免覆盖非空值或触发前端 null 判断）。 */
    public Map<String, Object> toMap(Object bean) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map = om.convertValue(bean, LinkedHashMap.class);
        map.values().removeIf(Objects::isNull);
        return map;
    }

    /**
     * 按类型组装实例列表：同 node|instance 去重、刷新 up 状态、补 nodeIp，并按类型回填时序指标。
     * K8s 由专门的 K8sInstancesController 处理，未知类型原样返回快照字段副本。
     */
    public List<Map<String, Object>> assemble(String type, List<HostSnapshot> items) {
        if (!"redis".equals(type) && !"mysql".equals(type) && !"docker".equals(type)
                && !GENERIC_METRICS.containsKey(type)) {
            List<Map<String, Object>> plain = new ArrayList<>();
            for (HostSnapshot item : items) {
                plain.add(new LinkedHashMap<>(item.fields()));
            }
            return plain;
        }

        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        Map<String, Node> hostByKey = new HashMap<>();
        for (HostSnapshot item : items) {
            Map<String, Object> map = new LinkedHashMap<>(item.fields());
            String instNode = str(map.get("node"));
            if (instNode.isEmpty() && item.host() != null) {
                instNode = item.host().hostname;
            }
            if (instNode.isEmpty()) {
                continue;
            }
            map.put("node", instNode);
            String key = instNode + "|" + str(map.get("instance"));
            Map<String, Object> prev = byKey.get(key);
            if (prev == null) {
                byKey.put(key, map);
                hostByKey.put(key, item.host());
            } else {
                // 多主机重复上报同一实例时只合并非空元信息，存活取或（稍后由时序 up 统一校准）。
                mergeMetaNonNull(prev, map);
                prev.put("up", bool(prev.get("up")) || bool(map.get("up")));
            }
        }

        mergeUpSamples(type, byKey, hostByKey);
        for (Map.Entry<String, Map<String, Object>> e : byKey.entrySet()) {
            fillNodeIp(e.getValue(), hostByKey.get(e.getKey()));
        }

        switch (type) {
            case "redis" -> fillRedis(new ArrayList<>(byKey.values()));
            case "mysql" -> fillFlatMetrics(new ArrayList<>(byKey.values()), MYSQL_FIELDS);
            case "docker" -> fillFlatMetrics(new ArrayList<>(byKey.values()), DOCKER_FIELDS);
            default -> fillMetricsArray(type, new ArrayList<>(byKey.values()));
        }

        List<Map<String, Object>> out = new ArrayList<>(byKey.values());
        out.sort(Comparator.comparing(m -> str(m.get("instance"))));
        return out;
    }

    /** 以时序库 up 指标最新样本校准实例存活与标签元信息；无样本且节点离线时强制 up=false。 */
    private void mergeUpSamples(String type, Map<String, Map<String, Object>> byKey, Map<String, Node> hostByKey) {
        Map<String, Series> upLatest = latestSeriesByNodeInstance(safeInstant(MiddlewareTypes.upMetric(type)));
        for (Map.Entry<String, Map<String, Object>> e : byKey.entrySet()) {
            Map<String, Object> row = e.getValue();
            Series upSeries = upLatest.get(e.getKey());
            if (upSeries != null) {
                row.put("up", last(upSeries).value() > 0);
                Map<String, String> labels = labels(upSeries);
                // 指标标签反映最新配置：非空标签覆盖快照值，避免改分组后界面仍显示旧分组。
                for (String key : List.of("name", "group", "role", "version", "topology", "database")) {
                    String v = labels.get(key);
                    if (v != null && !v.isBlank()) {
                        row.put(key, v);
                    }
                }
                if (row.get("name") == null || str(row.get("name")).isBlank()) {
                    row.put("name", row.get("group"));
                }
                if ("redis".equals(type)) {
                    String replicaOf = labels.get("replica_of");
                    if (replicaOf != null && !replicaOf.isBlank() && str(row.get("replicaOf")).isEmpty()) {
                        row.put("replicaOf", replicaOf);
                    }
                }
            } else {
                String instNode = str(row.get("node"));
                Node host = nodes.get(instNode).orElse(hostByKey.get(e.getKey()));
                if (host != null && host.status != null && !"online".equals(host.status)) {
                    row.put("up", false);
                }
            }
        }
    }

    /** 回填实例 nodeIp（优先实例 node 对应主机 IP，回退快照所属节点 IP）。 */
    private void fillNodeIp(Map<String, Object> row, Node fallbackHost) {
        String node = str(row.get("node"));
        String ip = nodes.get(node).map(n -> n.ip).orElse(null);
        if ((ip == null || ip.isBlank()) && fallbackHost != null) {
            ip = fallbackHost.ip;
        }
        if (ip != null && !ip.isBlank()) {
            row.put("nodeIp", ip);
        }
    }

    /** Redis：扁平指标、哨兵/主从标签、集群组级指标与 slot 区间。 */
    private void fillRedis(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> byNodeInst = indexByNodeInstance(rows);
        for (Map.Entry<String, String> entry : REDIS_FIELDS.entrySet()) {
            for (Map<String, Object> row : rows) {
                row.put(entry.getValue(), 0.0);
            }
            Map<String, Series> latest = latestSeriesByNodeInstance(safeInstant(entry.getKey()));
            for (Map.Entry<String, Series> s : latest.entrySet()) {
                Map<String, Object> row = byNodeInst.get(s.getKey());
                if (row == null) {
                    continue;
                }
                row.put(entry.getValue(), round2(last(s.getValue()).value()));
                String sm = labels(s.getValue()).get("sentinel_master_of");
                if (sm != null && !sm.isBlank() && str(row.get("replicaOf")).isEmpty()) {
                    row.put("replicaOf", "sentinel:" + sm);
                }
            }
        }

        // 集群级指标只上报在入口实例，按 node|group 取最新值投影到组内所有 cluster 实例。
        for (Map.Entry<String, String> entry : REDIS_CLUSTER_FIELDS.entrySet()) {
            Map<String, Point> groupLatest = new HashMap<>();
            for (Series s : safeInstant(entry.getKey())) {
                Map<String, String> labels = labels(s);
                String node = labels.get("node");
                String group = labels.get("group");
                if (node == null || node.isBlank() || group == null || group.isBlank() || s.points().isEmpty()) {
                    continue;
                }
                Point p = last(s);
                String key = node + "|" + group;
                Point prev = groupLatest.get(key);
                if (prev == null || p.timestamp() >= prev.timestamp()) {
                    groupLatest.put(key, p);
                }
            }
            for (Map<String, Object> row : rows) {
                if (!"cluster".equalsIgnoreCase(str(row.get("topology")))) {
                    continue;
                }
                Point p = groupLatest.get(str(row.get("node")) + "|" + str(row.get("group")));
                if (p != null) {
                    row.put(entry.getValue(), round2(p.value()));
                }
            }
        }

        // slot 区间元信息指标：range 标签去重并按起始槽位升序排列。
        Map<String, TreeMap<Integer, String>> ranges = new HashMap<>();
        for (Series s : safeInstant("redis_cluster_slot_range")) {
            Map<String, String> labels = labels(s);
            String node = labels.get("node");
            String instance = labels.get("instance");
            String range = labels.get("range");
            if (node == null || instance == null || range == null || range.isBlank()) {
                continue;
            }
            String key = node + "|" + instance;
            ranges.computeIfAbsent(key, k -> new TreeMap<>()).putIfAbsent(slotRangeStart(range), range);
        }
        for (Map.Entry<String, TreeMap<Integer, String>> e : ranges.entrySet()) {
            Map<String, Object> row = byNodeInst.get(e.getKey());
            if (row != null && !e.getValue().isEmpty()) {
                row.put("slotRanges", new ArrayList<>(e.getValue().values()));
            }
        }
    }

    /** 扁平字段指标回填（未查到序列的字段保持默认 0.0，与 Go 值类型行为一致）。 */
    private void fillFlatMetrics(List<Map<String, Object>> rows, Map<String, String> metricToField) {
        Map<String, Map<String, Object>> byNodeInst = indexByNodeInstance(rows);
        for (Map.Entry<String, String> entry : metricToField.entrySet()) {
            for (Map<String, Object> row : rows) {
                row.putIfAbsent(entry.getValue(), 0.0);
            }
            Map<String, Series> latest = latestSeriesByNodeInstance(safeInstant(entry.getKey()));
            for (Map.Entry<String, Series> s : latest.entrySet()) {
                Map<String, Object> row = byNodeInst.get(s.getKey());
                if (row != null) {
                    row.put(entry.getValue(), round2(last(s.getValue()).value()));
                }
            }
        }
    }

    /** 为通用类型生成 metrics 数组（仅包含有样本的指标，避免用假 0 冒充缺失数据）并回填 uptime。 */
    private void fillMetricsArray(String type, List<Map<String, Object>> rows) {
        List<MetricDef> defs = GENERIC_METRICS.get(type);
        String uptimeMetric = UPTIME_METRICS.get(type);
        Map<String, Map<String, Map<String, Object>>> metricsByInst = new HashMap<>();
        Map<String, Double> uptimeByInst = new HashMap<>();

        // 外层按声明顺序遍历指标、内层写入 LinkedHashMap，天然保证每个实例的 metrics 顺序与声明一致。
        for (MetricDef def : defs) {
            Map<String, Series> latest = latestSeriesByNodeInstance(safeInstant(def.metric()));
            for (Map.Entry<String, Series> e : latest.entrySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("key", def.metric());
                item.put("label", def.label());
                item.put("value", round2(last(e.getValue()).value() * def.scale()));
                item.put("unit", def.unit());
                metricsByInst.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).put(def.metric(), item);
            }
        }

        // uptime 指标刻意不放进 metrics 列表（避免详情网格重复展示），单独投影到顶层 uptime 字段。
        if (uptimeMetric != null) {
            Map<String, Series> latestUptime = latestSeriesByNodeInstance(safeInstant(uptimeMetric));
            for (Map.Entry<String, Series> e : latestUptime.entrySet()) {
                uptimeByInst.put(e.getKey(), round2(last(e.getValue()).value()));
            }
        }

        for (Map<String, Object> row : rows) {
            String key = str(row.get("node")) + "|" + str(row.get("instance"));
            row.put("metrics", new ArrayList<>(metricsByInst.getOrDefault(key, Map.of()).values()));
            if (uptimeByInst.containsKey(key)) {
                row.put("uptime", uptimeByInst.get(key));
            }
        }
    }

    /**
     * 汇总 MySQL cluster 拓扑实例的集群健康摘要：{name, mode, fault, members}。
     * 分组键与前端 MySQLTab 保持一致（group || name || instance），直接复用告警侧 ClusterFault 判定。
     */
    public List<Map<String, Object>> mysqlClusters(List<Map<String, Object>> instances) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : instances) {
            if (!"cluster".equalsIgnoreCase(str(row.get("topology")))) {
                continue;
            }
            String name = firstNonBlank(str(row.get("group")), firstNonBlank(str(row.get("name")), str(row.get("instance"))));
            groups.computeIfAbsent(name, k -> new ArrayList<>()).add(row);
        }
        if (groups.isEmpty()) {
            return List.of();
        }

        // GR 元数据一次性跨节点查询，减少按节点逐台查询的往返。
        Map<String, Boolean> modes = loadGrModes();
        Map<String, List<String>> views = new HashMap<>();
        Map<String, Map<String, String>> states = new HashMap<>();
        loadGrViews(views, states);

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : groups.entrySet()) {
            List<ClusterFault.Member> members = new ArrayList<>();
            int single = 0;
            int multi = 0;
            for (Map<String, Object> row : e.getValue()) {
                String node = str(row.get("node"));
                String instance = str(row.get("instance"));
                String grKey = node + "|" + instance;
                Boolean mode = modes.get(grKey);
                if (mode != null) {
                    if (mode) {
                        single++;
                    } else {
                        multi++;
                    }
                }
                boolean up = bool(row.get("up"));
                members.add(new ClusterFault.Member(node, instance, str(row.get("group")),
                        str(row.get("role")), str(row.get("topology")), up, up ? 1 : 0,
                        mode, views.get(grKey), states.get(grKey)));
            }
            String modeText = single > 0 && multi == 0 ? "single" : (multi > 0 && single == 0 ? "multi" : "unknown");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", e.getKey());
            item.put("mode", modeText);
            item.put("fault", ClusterFault.classify(members));
            item.put("members", members.size());
            out.add(item);
        }
        out.sort(Comparator.comparing(m -> str(m.get("name"))));
        return out;
    }

    /** 读取各节点实例的 GR 单主模式（mysql_gr_single_primary_mode）最新样本。 */
    private Map<String, Boolean> loadGrModes() {
        Map<String, Boolean> modes = new HashMap<>();
        Map<String, Long> latestTs = new HashMap<>();
        for (Series s : safeLookback("mysql_gr_single_primary_mode")) {
            Map<String, String> labels = labels(s);
            String key = str(labels.get("node")) + "|" + str(labels.get("instance"));
            if (labels.get("instance") == null || labels.get("instance").isBlank() || s.points().isEmpty()) {
                continue;
            }
            Point p = last(s);
            Long prev = latestTs.get(key);
            if (prev != null && p.timestamp() <= prev) {
                continue;
            }
            latestTs.put(key, p.timestamp());
            modes.put(key, p.value() > 0.5);
        }
        return modes;
    }

    /**
     * 读取各观察者（实例）最新一轮组视图（mysql_gr_view_member）：只采纳该观察者最大时间戳那一轮的成员，
     * 避免把上一轮的旧成员混入而掩盖脑裂。
     */
    private void loadGrViews(Map<String, List<String>> views, Map<String, Map<String, String>> states) {
        Map<String, Map<String, Long>> memberTs = new HashMap<>();
        Map<String, Long> latestTs = new HashMap<>();
        Map<String, Map<String, String>> memberState = new HashMap<>();
        for (Series s : safeLookback("mysql_gr_view_member")) {
            Map<String, String> labels = labels(s);
            String node = labels.get("node");
            String instance = labels.get("instance");
            String member = labels.get("member");
            if (node == null || node.isBlank() || instance == null || instance.isBlank()
                    || member == null || member.isBlank() || s.points().isEmpty()) {
                continue;
            }
            String key = node + "|" + instance;
            Point p = last(s);
            Map<String, Long> byMember = memberTs.computeIfAbsent(key, k -> new HashMap<>());
            Long prev = byMember.get(member);
            if (prev == null || p.timestamp() > prev) {
                byMember.put(member, p.timestamp());
                memberState.computeIfAbsent(key, k -> new HashMap<>()).put(member, grStateText(p.value()));
            }
            latestTs.merge(key, p.timestamp(), Math::max);
        }
        for (Map.Entry<String, Map<String, Long>> e : memberTs.entrySet()) {
            long latest = latestTs.getOrDefault(e.getKey(), 0L);
            List<String> members = new ArrayList<>();
            Map<String, String> viewStates = new HashMap<>();
            for (Map.Entry<String, Long> me : e.getValue().entrySet()) {
                if (me.getValue() != latest) {
                    continue;
                }
                members.add(me.getKey());
                String state = memberState.getOrDefault(e.getKey(), Map.of()).get(me.getKey());
                if (state != null) {
                    viewStates.put(me.getKey(), state);
                }
            }
            members.sort(String::compareTo);
            views.put(e.getKey(), members);
            states.put(e.getKey(), viewStates);
        }
    }

    /**
     * Docker daemon 主机聚合列表（/docker/containers 响应的 hosts 字段）：
     * 以 docker_containers_total 指标枚举 daemon，补容器运行/停止数与镜像数，只保留可见节点。
     */
    public List<Map<String, Object>> dockerHosts(Set<String> visibleNodeNames) {
        if (visibleNodeNames == null || visibleNodeNames.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, Object>> hosts = new LinkedHashMap<>();
        for (Series s : safeInstant("docker_containers_total")) {
            Map<String, String> labels = labels(s);
            String node = labels.get("node");
            String daemon = labels.get("instance");
            if (node == null || node.isBlank() || daemon == null || daemon.isBlank()
                    || !visibleNodeNames.contains(node) || s.points().isEmpty()) {
                continue;
            }
            String key = node + "|" + daemon;
            if (hosts.containsKey(key)) {
                continue;
            }
            Node hostNode = nodes.get(node).orElse(null);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("node", node);
            h.put("daemon", daemon);
            h.put("ip", hostFromDaemon(daemon));
            h.put("nodeIp", hostNode != null && hostNode.ip != null ? hostNode.ip : "");
            String group = labels.get("group");
            h.put("group", group != null && !group.isBlank() ? group : (hostNode != null ? hostNode.group : ""));
            h.put("up", true);
            h.put("containersTotal", round2(last(s).value()));
            h.put("containersRunning", 0.0);
            h.put("containersStopped", 0.0);
            h.put("imagesTotal", 0.0);
            hosts.put(key, h);
        }

        fillDaemonMetric(hosts, "docker_containers_running", "containersRunning");
        fillDaemonMetric(hosts, "docker_containers_stopped", "containersStopped");
        fillDaemonMetric(hosts, "docker_images_total", "imagesTotal");

        List<Map<String, Object>> out = new ArrayList<>(hosts.values());
        out.sort(Comparator.comparing(h -> str(h.get("node"))));
        return out;
    }

    /** 回填 daemon 维度指标到 hosts 列表（按 node|instance(daemon) 匹配最新序列）。 */
    private void fillDaemonMetric(Map<String, Map<String, Object>> hosts, String metric, String field) {
        Map<String, Series> latest = latestSeriesByNodeInstance(safeInstant(metric));
        for (Map.Entry<String, Series> e : latest.entrySet()) {
            Map<String, Object> h = hosts.get(e.getKey());
            if (h != null) {
                h.put(field, round2(last(e.getValue()).value()));
            }
        }
    }

    /** 从 daemon 地址中提取主机部分（去掉协议前缀、路径与端口）。 */
    private static String hostFromDaemon(String daemon) {
        String s = daemon == null ? "" : daemon.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash > 0) {
            // Unix socket 形式（如 /var/run/docker.sock）没有主机部分，原样保留便于辨识。
            if (slash == 0) {
                return s;
            }
            s = s.substring(0, slash);
        }
        int colon = s.indexOf(':');
        return colon > 0 ? s.substring(0, colon) : s;
    }

    /** 合并非空元信息：只在新值为非 null/非空字符串时覆盖。 */
    private static void mergeMetaNonNull(Map<String, Object> dst, Map<String, Object> src) {
        for (Map.Entry<String, Object> e : src.entrySet()) {
            Object v = e.getValue();
            if (v == null || (v instanceof String s && s.isBlank())) {
                continue;
            }
            dst.put(e.getKey(), v);
        }
    }

    /** 按 node|instance 索引实例行。 */
    private static Map<String, Map<String, Object>> indexByNodeInstance(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            out.putIfAbsent(str(row.get("node")) + "|" + str(row.get("instance")), row);
        }
        return out;
    }

    /** 即时查询失败时降级为空列表，单个指标异常不拖垮整页。 */
    private List<Series> safeInstant(String metric) {
        try {
            return vm.queryInstant(null, metric, Map.of());
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 回看窗口查询失败时降级为空列表（用于 GR 元数据，避免误报脑裂）。 */
    private List<Series> safeLookback(String metric) {
        try {
            return vm.queryLookback(null, metric, Map.of(), Duration.ofMillis(FRESH_SAMPLE_WINDOW_MS));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 将即时查询序列按 node|instance 聚合，仅保留样本时间戳最新的一条，剔除已恢复的 up=0 旧序列。 */
    private static Map<String, Series> latestSeriesByNodeInstance(List<Series> series) {
        Map<String, Series> out = new HashMap<>();
        for (Series s : series) {
            if (s == null || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            String node = labels(s).get("node");
            String instance = labels(s).get("instance");
            if (node == null || node.isBlank() || instance == null || instance.isBlank()) {
                continue;
            }
            String key = node + "|" + instance;
            Series prev = out.get(key);
            if (prev == null || last(s).timestamp() >= last(prev).timestamp()) {
                out.put(key, s);
            }
        }
        return out;
    }

    /** 读取序列标签（null 安全）。 */
    private static Map<String, String> labels(Series s) {
        return s.labels() == null ? Map.of() : s.labels();
    }

    /** 取序列最后一个数据点（调用前需保证 points 非空）。 */
    private static Point last(Series s) {
        List<Point> points = s.points();
        return points.get(points.size() - 1);
    }

    /** 字符串化（null 转空串）。 */
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 布尔化（兼容 Boolean 与数值）。 */
    private static boolean bool(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.doubleValue() != 0;
        }
        return false;
    }

    /** 第一个非空字符串。 */
    private static String firstNonBlank(String a, String b) {
        return a == null || a.isBlank() ? b : a;
    }

    /** GR 成员状态数值映射为 ONLINE/RECOVERING/OFFLINE，与告警侧口径一致。 */
    private static String grStateText(double value) {
        if (value >= 0.75) {
            return "ONLINE";
        }
        if (value >= 0.25) {
            return "RECOVERING";
        }
        return "OFFLINE";
    }

    /** 解析 slot 区间起始槽位（如 "0-5460" -> 0），解析失败排到最后。 */
    private static int slotRangeStart(String range) {
        try {
            int idx = range.indexOf('-');
            String head = idx > 0 ? range.substring(0, idx) : range;
            return Integer.parseInt(head.trim());
        } catch (RuntimeException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** 保留两位小数。 */
    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
