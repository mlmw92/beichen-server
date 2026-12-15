package com.inspur.beichen.ingest;

import org.springframework.stereotype.Component;

import java.util.*;

/** 指标富化器：补齐 group/node 标签，并把进程、中间件、Nginx 访问统计等快照派生为时序指标。 */
@Component
public class MetricEnricher {

    /**
     * 生成待写入时序库的完整指标列表：先复制原始指标并补 group，
     * 再追加进程、Redis/K8s/MySQL 等实例存活指标与 Nginx 访问日志派生指标。
     */
    public List<Metric> enrich(ReportPayload p) {
        List<Metric> out = new ArrayList<>();
        if (p.metrics != null) {
            for (Metric m : p.metrics) {
                if (m == null) continue;
                Metric copy = new Metric();
                copy.node = (m.node == null || m.node.isBlank()) ? p.node : m.node;
                copy.name = m.name;
                copy.value = m.value;
                copy.timestamp = m.timestamp;
                copy.labels = m.labels == null ? new HashMap<>() : new HashMap<>(m.labels);
                if (copy.labels.get("group") == null || copy.labels.get("group").isBlank()) {
                    copy.labels.put("group", p.group == null ? "" : p.group);
                }
                out.add(copy);
            }
        }
        if (p.processes != null) {
            for (ProcessStat ps : p.processes) {
                if (ps == null) continue;
                Map<String, String> labels = new HashMap<>();
                labels.put("group", p.group == null ? "" : p.group);
                labels.put("pid", String.valueOf(ps.pid));
                labels.put("comm", ps.name == null ? "" : ps.name);
                out.add(metric(p.node, "proc_cpu", labels, ps.cpu, p.reportAt));
                out.add(metric(p.node, "proc_mem", labels, ps.mem, p.reportAt));
            }
        }
        if (p.redisInstances != null) {
            for (ReportPayload.RedisInstance i : p.redisInstances) {
                if (i == null) continue;
                Map<String, String> labels = new HashMap<>();
                labels.put("group", groupOr(i.group, p.group));
                labels.put("instance", i.instance);
                labels.put("name", i.name);
                labels.put("role", i.role);
                labels.put("topology", i.topology);
                labels.put("version", i.version);
                if (i.replicaOf != null && !i.replicaOf.isBlank()) {
                    labels.put("replica_of", i.replicaOf);
                }
                out.add(metric(p.node, "redis_instance_up", labels, i.up ? 1 : 0, p.reportAt));
            }
        }
        if (p.k8sInstances != null) {
            for (ReportPayload.K8sInstance i : p.k8sInstances) {
                if (i == null) continue;
                Map<String, String> labels = new HashMap<>();
                labels.put("group", groupOr(i.group, p.group));
                labels.put("instance", i.instance);
                labels.put("name", i.name);
                labels.put("version", i.version);
                out.add(metric(p.node, "k8s_cluster_up", labels, i.up ? 1 : 0, p.reportAt));
            }
        }
        if (p.nginxAccessStats != null) {
            for (ReportPayload.NginxAccessStat st : p.nginxAccessStats) {
                if (st == null) continue;
                Map<String, String> base = new LinkedHashMap<>();
                base.put("group", groupOr(st.group, p.group));
                base.put("instance", st.instance == null ? "" : st.instance);
                out.add(metric(p.node, "nginx_access_requests", new LinkedHashMap<>(base), st.requests, p.reportAt));
                out.add(metric(p.node, "nginx_access_bytes", new LinkedHashMap<>(base), st.bytes, p.reportAt));
                if (st.periodSec > 0) {
                    out.add(metric(p.node, "nginx_access_requests_rate", new LinkedHashMap<>(base),
                            st.requests / st.periodSec, p.reportAt));
                    out.add(metric(p.node, "nginx_access_bytes_rate", new LinkedHashMap<>(base),
                            st.bytes / st.periodSec, p.reportAt));
                }
                if (st.avgLatency > 0) {
                    out.add(metric(p.node, "nginx_access_avg_latency", new LinkedHashMap<>(base),
                            st.avgLatency, p.reportAt));
                }
                if (st.statusCount != null) {
                    for (Map.Entry<String, Double> e : st.statusCount.entrySet()) {
                        Map<String, String> labels = new LinkedHashMap<>(base);
                        labels.put("status", e.getKey());
                        out.add(metric(p.node, "nginx_access_requests_by_status", labels,
                                e.getValue() == null ? 0 : e.getValue(), p.reportAt));
                    }
                }
            }
        }
        ensureInstanceUp(out, p, "mysql_instance_up", p.mysqlInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> i.role, i -> i.topology, i -> i.version, i -> i.up);
        ensureInstanceUp(out, p, "postgres_instance_up", p.postgresInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> i.role, i -> i.topology, i -> i.version, i -> i.up,
                i -> Collections.singletonMap("database", i.database == null ? "" : i.database));
        ensureInstanceUp(out, p, "nginx_instance_up", p.nginxInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> null, i -> null, i -> i.version, i -> i.up);
        ensureInstanceUp(out, p, "kafka_instance_up", p.kafkaInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> i.role, i -> null, i -> i.version, i -> i.up);
        ensureInstanceUp(out, p, "mongodb_instance_up", p.mongoInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> i.role, i -> i.topology, i -> i.version, i -> i.up);
        ensureInstanceUp(out, p, "fastdfs_instance_up", p.fastdfsInstances,
                i -> i.instance, i -> i.group, i -> i.name, i -> i.role, i -> null, i -> null, i -> i.up);
        return out;
    }

    /**
     * 为指定中间件实例追加 &lt;type&gt;_instance_up 指标（无额外标签的重载，等价于传入空 extraLabels）。
     */
    private static <T> void ensureInstanceUp(List<Metric> out, ReportPayload p, String name, List<T> instances,
                                             java.util.function.Function<T, String> instance,
                                             java.util.function.Function<T, String> group,
                                             java.util.function.Function<T, String> alias,
                                             java.util.function.Function<T, String> role,
                                             java.util.function.Function<T, String> topology,
                                             java.util.function.Function<T, String> version,
                                             java.util.function.Predicate<T> up) {
        ensureInstanceUp(out, p, name, instances, instance, group, alias, role, topology, version, up, i -> Map.of());
    }

    /**
     * 为指定中间件实例追加 &lt;type&gt;_instance_up 指标；若同指标同实例已存在则跳过，
     * 避免 Agent 原始指标与派生指标重复。
     */
    private static <T> void ensureInstanceUp(List<Metric> out, ReportPayload p, String name, List<T> instances,
                                             java.util.function.Function<T, String> instance,
                                             java.util.function.Function<T, String> group,
                                             java.util.function.Function<T, String> alias,
                                             java.util.function.Function<T, String> role,
                                             java.util.function.Function<T, String> topology,
                                             java.util.function.Function<T, String> version,
                                             java.util.function.Predicate<T> up,
                                             java.util.function.Function<T, Map<String, String>> extraLabels) {
        if (instances == null) return;
        for (T i : instances) {
            if (i == null) continue;
            String instanceLabel = Objects.toString(instance.apply(i), "");
            boolean exists = out.stream().anyMatch(m -> name.equals(m.name)
                    && (m.labels == null || m.labels.get("instance") == null
                    || m.labels.get("instance").isBlank()
                    || instanceLabel.equals(m.labels.get("instance"))));
            if (exists) continue;
            Map<String, String> labels = new HashMap<>();
            labels.put("group", groupOr(group.apply(i), p.group));
            labels.put("instance", instanceLabel);
            labels.put("name", alias.apply(i));
            if (role.apply(i) != null) labels.put("role", role.apply(i));
            if (topology.apply(i) != null) labels.put("topology", topology.apply(i));
            if (version.apply(i) != null) labels.put("version", version.apply(i));
            Map<String, String> extra = extraLabels.apply(i);
            if (extra != null) labels.putAll(extra);
            out.add(metric(p.node, name, labels, up.test(i) ? 1 : 0, p.reportAt));
        }
    }

    /** 构造一条指标样本。 */
    private static Metric metric(String node, String name, Map<String, String> labels, double value, long ts) {
        Metric m = new Metric();
        m.node = node;
        m.name = name;
        m.labels = labels;
        m.value = value;
        m.timestamp = ts;
        return m;
    }

    /** 优先取实例自身分组，空时回退到报文分组。 */
    private static String groupOr(String value, String fallback) {
        return value == null || value.isBlank() ? (fallback == null ? "" : fallback) : value;
    }
}
