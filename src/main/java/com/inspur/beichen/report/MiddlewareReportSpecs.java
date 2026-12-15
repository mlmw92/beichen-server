package com.inspur.beichen.report;

import java.util.List;
import java.util.Map;

/** 报告侧内置的 15 类中间件指标规格（与英招 mwreg/builtin.go 对齐，类型键统一用 k8s）。 */
public final class MiddlewareReportSpecs {

    /**
     * 单类中间件的报告指标规格。
     *
     * @param key               中间件类型键
     * @param upMetric          存活指标名
     * @param upLabels          存活指标标签过滤条件
     * @param connMetric        连接数指标名（无则为 null）
     * @param keyMetrics        关键指标名列表
     * @param throughputMetric  吞吐量指标名（无则为 null）
     * @param presenceUp        是否以指标存在即视为存活（如 docker）
     */
    public record Spec(String key, String upMetric, Map<String, String> upLabels,
                       String connMetric, List<String> keyMetrics,
                       String throughputMetric, boolean presenceUp) {
    }

    public static final List<Spec> ALL = List.of(
            spec("redis", "redis_instance_up", "redis_connected_clients", "redis_ops_per_sec",
                    "redis_connected_clients", "redis_maxclients", "redis_used_memory_percent",
                    "redis_used_memory", "redis_hit_rate", "redis_cmd_latency_ms", "redis_ops_per_sec",
                    "redis_replication_lag", "redis_evicted_keys", "redis_rejected_connections"),
            spec("mysql", "mysql_instance_up", "mysql_threads_connected", "mysql_queries_per_sec",
                    "mysql_threads_connected", "mysql_max_connections", "mysql_innodb_buffer_pool_hit_rate",
                    "mysql_queries_per_sec", "mysql_seconds_behind_master", "mysql_slow_queries",
                    "mysql_query_latency_ms"),
            spec("postgres", "postgres_instance_up", "postgres_numbackends", null,
                    "postgres_numbackends", "postgres_max_connections", "postgres_cache_hit_ratio",
                    "postgres_replication_lag_bytes", "postgres_query_latency_ms"),
            spec("nginx", "nginx_instance_up", "nginx_active_connections", null,
                    "nginx_active_connections", "nginx_access_requests_rate"),
            spec("kafka", "kafka_instance_up", null, null,
                    "kafka_broker_count", "kafka_offline_partitions", "kafka_under_replicated_partitions",
                    "kafka_consumer_lag", "kafka_active_controller_count", "kafka_topic_count"),
            new Spec("docker", "docker_containers_total", Map.of(), null,
                    List.of("docker_containers_total", "docker_containers_running",
                            "docker_containers_stopped", "docker_images_total"), null, true),
            spec("rocketmq", "rocketmq_instance_up", null, null,
                    "rocketmq_broker_count", "rocketmq_message_accumulation", "rocketmq_consumer_lag",
                    "rocketmq_topic_count"),
            spec("k8s", "k8s_cluster_up", null, null,
                    "k8s_nodes_total", "k8s_nodes_ready", "k8s_pods_running",
                    "k8s_pods_pending", "k8s_pods_failed", "k8s_deployments_unhealthy"),
            spec("mongodb", "mongodb_up", null, null,
                    "mongodb_connections_current", "mongodb_connections_available",
                    "mongodb_repl_lag", "mongodb_repl_health", "mongodb_mem_resident_bytes"),
            spec("fastdfs", "fastdfs_up", null, null,
                    "fastdfs_storage_count", "fastdfs_storage_online_count",
                    "fastdfs_total_space", "fastdfs_free_space", "fastdfs_used_space"),
            spec("rabbitmq", "rabbitmq_instance_up", "rabbitmq_connections", null,
                    "rabbitmq_connections", "rabbitmq_queues", "rabbitmq_queue_messages",
                    "rabbitmq_consumers", "rabbitmq_publishers", "rabbitmq_process_memory_bytes",
                    "rabbitmq_fd_used"),
            spec("elasticsearch", "es_instance_up", "es_nodes", null,
                    "es_cluster_status", "es_nodes", "es_data_nodes", "es_active_shards",
                    "es_primary_shards", "es_unassigned_shards"),
            spec("clickhouse", "clickhouse_instance_up", "clickhouse_tcp_connections", null,
                    "clickhouse_tcp_connections", "clickhouse_http_connections",
                    "clickhouse_queries_running", "clickhouse_merges_running",
                    "clickhouse_uptime_seconds"),
            spec("nacos", "nacos_instance_up", null, null, "nacos_instance_up"),
            spec("zookeeper", "zookeeper_instance_up", null, null,
                    "zookeeper_avg_latency", "zookeeper_outstanding_requests",
                    "zookeeper_alive_connections", "zookeeper_znode_count",
                    "zookeeper_followers", "zookeeper_synced_followers"));

    /** 工具类，禁止实例化。 */
    private MiddlewareReportSpecs() {
    }

    /** 构造无标签过滤、非 presenceUp 模式的规格。 */
    private static Spec spec(String key, String upMetric, String connMetric, String throughput,
                             String... keyMetrics) {
        return new Spec(key, upMetric, Map.of(), connMetric, List.of(keyMetrics), throughput, false);
    }
}
