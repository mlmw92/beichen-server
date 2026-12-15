package com.inspur.beichen.host;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置中间件类型清单，逐项对照英招 Go 版 mwreg.builtinTypes。
 * key 同时是指标名前缀；顺序稳定，前端 Tab 与卡片依赖它。
 */
public final class MiddlewareTypes {

    /** 类型 key -> 显示名（保持插入顺序）。 */
    private static final Map<String, String> TYPES = new LinkedHashMap<>();
    /** 各类中间件的存活指标名，逐项对照 Go 版 mwreg.builtinTypes.UpMetric。 */
    private static final Map<String, String> UP_METRICS = new LinkedHashMap<>();

    static {
        TYPES.put("redis", "Redis");
        TYPES.put("mysql", "MySQL");
        TYPES.put("postgres", "PostgreSQL");
        TYPES.put("nginx", "Nginx");
        TYPES.put("kafka", "Kafka");
        TYPES.put("docker", "Docker");
        TYPES.put("rocketmq", "RocketMQ");
        TYPES.put("k8s", "Kubernetes");
        TYPES.put("mongodb", "MongoDB");
        TYPES.put("fastdfs", "FastDFS");
        TYPES.put("rabbitmq", "RabbitMQ");
        TYPES.put("elasticsearch", "Elasticsearch");
        TYPES.put("clickhouse", "ClickHouse");
        TYPES.put("nacos", "Nacos");
        TYPES.put("zookeeper", "ZooKeeper");

        // 命名并不统一：多数是 <mw>_instance_up，MongoDB/FastDFS 是 <mw>_up，
        // K8s 是 k8s_cluster_up，Docker 按容器维度 docker_container_up。
        UP_METRICS.put("redis", "redis_instance_up");
        UP_METRICS.put("mysql", "mysql_instance_up");
        UP_METRICS.put("postgres", "postgres_instance_up");
        UP_METRICS.put("nginx", "nginx_instance_up");
        UP_METRICS.put("kafka", "kafka_instance_up");
        UP_METRICS.put("docker", "docker_container_up");
        UP_METRICS.put("rocketmq", "rocketmq_instance_up");
        UP_METRICS.put("k8s", "k8s_cluster_up");
        UP_METRICS.put("mongodb", "mongodb_up");
        UP_METRICS.put("fastdfs", "fastdfs_up");
        UP_METRICS.put("rabbitmq", "rabbitmq_instance_up");
        UP_METRICS.put("elasticsearch", "es_instance_up");
        UP_METRICS.put("clickhouse", "clickhouse_instance_up");
        UP_METRICS.put("nacos", "nacos_instance_up");
        UP_METRICS.put("zookeeper", "zookeeper_instance_up");
    }

    /** 工具类，禁止实例化。 */
    private MiddlewareTypes() {
    }

    /** 返回按稳定顺序排列的中间件类型 key 列表。 */
    public static List<String> keys() {
        return List.copyOf(TYPES.keySet());
    }

    /** 返回类型 key 到显示名的只读映射。 */
    public static Map<String, String> labels() {
        return Map.copyOf(TYPES);
    }

    /** 判断类型 key 是否为内置类型。 */
    public static boolean known(String key) {
        return key != null && TYPES.containsKey(key);
    }

    /** 服务离线规则使用的存活指标；未知服务退化为 redis（与 Go 版兜底一致）。 */
    public static String upMetric(String key) {
        return UP_METRICS.getOrDefault(key, "redis_instance_up");
    }
}
