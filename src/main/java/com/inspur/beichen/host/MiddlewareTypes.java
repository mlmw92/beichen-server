package com.inspur.beichen.host;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置中间件类型清单，逐项对照英招 Go 版 mwreg.builtinTypes。
 * key 同时是指标名前缀；顺序稳定，前端 Tab 与卡片依赖它。
 */
public final class MiddlewareTypes {

    private static final Map<String, String> TYPES = new LinkedHashMap<>();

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
    }

    private MiddlewareTypes() {
    }

    public static List<String> keys() {
        return List.copyOf(TYPES.keySet());
    }

    public static Map<String, String> labels() {
        return Map.copyOf(TYPES);
    }

    public static boolean known(String key) {
        return key != null && TYPES.containsKey(key);
    }
}
