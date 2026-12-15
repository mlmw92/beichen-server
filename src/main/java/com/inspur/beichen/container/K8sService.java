package com.inspur.beichen.container;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * K8s 直连查询与写操作：凭据来自 Server 侧 k8s-live.yaml，查询结果走白名单投影，
 * 不把 apiserver 原始对象透出（Pod env 值、ConfigMap data 等敏感内容不进响应）。
 */
public class K8sService {

    /** 结果类型：工作负载列表。 */
    static final String KIND_WORKLOADS = "container.workloads";
    /** 结果类型：Pod 列表。 */
    static final String KIND_PODS = "container.pods";
    /** 结果类型：事件列表。 */
    static final String KIND_EVENTS = "container.events";
    /** 结果类型：单对象详情。 */
    static final String KIND_OBJECT = "container.describe";
    /** 结果类型：Pod 日志。 */
    static final String KIND_LOGS = "container.logs";
    /** 结果类型：重启工作负载。 */
    static final String KIND_RESTART = "container.restart";
    /** 结果类型：扩缩容。 */
    static final String KIND_SCALE = "container.scale";
    /** 结果类型：删除 Pod。 */
    static final String KIND_DELETE = "container.delete";

    /** 工作负载列表上限。 */
    static final int MAX_WORKLOADS = 300;
    /** Pod 列表上限。 */
    static final int MAX_PODS = 500;
    /** 事件列表上限。 */
    static final int MAX_EVENTS = 200;
    /** 日志字节上限。 */
    static final int MAX_LOG_BYTES = 96 << 10;
    /** 单行日志最大码点数。 */
    static final int LOG_LINE_MAX_RUNES = 500;
    /** 副本数上限。 */
    static final int MAX_REPLICAS = 500;

    /** Pod 状态/容器等待原因到中文的映射。 */
    private static final Map<String, String> POD_STATUS_ZH = Map.ofEntries(
            Map.entry("Pending", "等待中"),
            Map.entry("Running", "运行中"),
            Map.entry("Succeeded", "已完成"),
            Map.entry("Failed", "已失败"),
            Map.entry("Unknown", "未知"),
            Map.entry("ContainerCreating", "创建中"),
            Map.entry("PodInitializing", "初始化中"),
            Map.entry("ErrImagePull", "镜像拉取失败"),
            Map.entry("ImagePullBackOff", "镜像拉取重试"),
            Map.entry("ErrImageNeverPull", "镜像禁止拉取"),
            Map.entry("ImageInspectError", "镜像检查失败"),
            Map.entry("InvalidImageName", "镜像名无效"),
            Map.entry("CreateContainerConfigError", "配置错误"),
            Map.entry("CreateContainerError", "创建失败"),
            Map.entry("RunContainerError", "启动失败"),
            Map.entry("CrashLoopBackOff", "崩溃重启中"),
            Map.entry("ContainerCannotRun", "无法运行"),
            Map.entry("ContainerStatusUnknown", "状态未知"),
            Map.entry("Completed", "已完成"),
            Map.entry("Error", "异常退出"),
            Map.entry("OOMKilled", "内存超限"),
            Map.entry("DeadlineExceeded", "执行超时"),
            Map.entry("StartError", "启动失败"),
            Map.entry("Evicted", "已被驱逐"),
            Map.entry("NodeLost", "节点失联"),
            Map.entry("Shutdown", "已关闭"));

    /** K8s 直连配置。 */
    private final K8sLiveConfig config;

    /** 创建 K8sService 实例，接收K8sLiveConfig。 */
    public K8sService(K8sLiveConfig config) {
        this.config = config;
    }

    /** 返回直连配置。 */
    public K8sLiveConfig config() {
        return config;
    }

    // ---- 连接 ----

    /** 获取指定集群的连接，未配置时抛 K8sProxyException。 */
    private K8sHttpClient.Conn conn(String cluster) {
        K8sLiveConfig.Cluster c = config.get(cluster)
                .orElseThrow(() -> new K8sProxyException(
                        "集群 \"" + cluster + "\" 未在 " + config.path() + " 中配置"));
        return K8sHttpClient.buildConn(c);
    }

    // ---- 只读查询 ----

    /** 查询工作负载列表（Deployment/StatefulSet/DaemonSet/Job），单个类型失败只记 notice。 */
    public ContainerQueryResult queryWorkloads(String cluster, String namespace) {
        K8sHttpClient.Conn conn = conn(cluster);
        String ns = namespace == null ? "" : namespace;
        ContainerQueryResult res = newResult(KIND_WORKLOADS, cluster, ns,
                List.of("类型", "命名空间", "名称", "期望", "就绪", "可用", "状态"));
        String appsBase = "/apis/apps/v1";
        String batchBase = "/apis/batch/v1";
        if (!ns.isEmpty()) {
            String esc = encPath(ns);
            appsBase += "/namespaces/" + esc;
            batchBase += "/namespaces/" + esc;
        }
        /** 工作负载查询目标：展示名称与对应 K8s API 路径。 */
        record Target(String label, String path) {
        }
        List<Target> targets = List.of(
                new Target("Deployment", appsBase + "/deployments"),
                new Target("StatefulSet", appsBase + "/statefulsets"),
                new Target("DaemonSet", appsBase + "/daemonsets"),
                new Target("Job", batchBase + "/jobs"));
        for (Target t : targets) {
            try {
                appendWorkloads(conn, res, t.label(), t.path() + "?limit=" + MAX_WORKLOADS);
            } catch (K8sProxyException e) {
                // 单个类型拉不到（例如没有 batch 权限）不该让整次查询失败
                appendNotice(res, t.label() + " 读取失败：" + e.getMessage());
            }
        }
        return res;
    }

    /** 拉取单一类型工作负载并追加行，按上限截断。 */
    private void appendWorkloads(K8sHttpClient.Conn conn, ContainerQueryResult res,
                                 String label, String path) {
        JsonNode list = safeNode(K8sHttpClient.getJSON(conn, path));
        JsonNode items = list.path("items");
        if (items.isArray()) {
            for (JsonNode it : items) {
                res.total++;
                if (res.rows.size() >= MAX_WORKLOADS) {
                    res.truncated = true;
                    continue;
                }
                String[] cells = workloadCells(label, it);
                res.addRow(label, text(it.path("metadata"), "namespace"),
                        text(it.path("metadata"), "name"),
                        cells[0], cells[1], cells[2], cells[3]);
            }
        }
        if (!text(list.path("metadata"), "continue").isEmpty()) {
            res.truncated = true;
        }
    }

    /** 计算工作负载行的 [期望副本, 就绪数, 可用数/补充信息, 状态] 四列。 */
    private static String[] workloadCells(String label, JsonNode it) {
        JsonNode status = it.path("status");
        String desired;
        String ready;
        String extra;
        String state;
        switch (label) {
            case "DaemonSet" -> {
                desired = String.valueOf(intField(status, "desiredNumberScheduled"));
                ready = String.valueOf(intField(status, "numberReady"));
                extra = String.valueOf(intField(status, "numberScheduled"));
                if ("0".equals(desired)) {
                    state = "无匹配节点";
                } else if (desired.equals(ready)) {
                    state = "就绪";
                } else {
                    state = "副本不足";
                }
            }
            case "Job" -> {
                desired = "—";
                ready = String.valueOf(intField(status, "active"));
                extra = "成功 " + intField(status, "succeeded") + " / 失败 " + intField(status, "failed");
                if (intField(status, "failed") > 0) {
                    state = "有失败";
                } else if (intField(status, "active") > 0) {
                    state = "运行中";
                } else {
                    state = "已完成";
                }
            }
            default -> {
                JsonNode replicas = it.path("spec").get("replicas");
                int n = replicas == null || replicas.isNull() ? 0 : replicas.asInt(0);
                desired = String.valueOf(n);
                ready = String.valueOf(intField(status, "readyReplicas"));
                extra = String.valueOf(intField(status, "availableReplicas"));
                if (n == 0) {
                    state = "已停止";
                } else if (intField(status, "readyReplicas") == n) {
                    state = "就绪";
                } else {
                    state = "副本不足";
                }
            }
        }
        return new String[]{desired, ready, extra, state};
    }

    /** 查询 Pod 列表（聚合容器就绪数、重启次数与有效状态）。 */
    public ContainerQueryResult queryPods(String cluster, String namespace) {
        K8sHttpClient.Conn conn = conn(cluster);
        String ns = namespace == null ? "" : namespace;
        ContainerQueryResult res = newResult(KIND_PODS, cluster, ns,
                List.of("命名空间", "名称", "状态", "就绪", "重启", "节点", "Pod IP"));
        String path = ns.isEmpty()
                ? "/api/v1/pods"
                : "/api/v1/namespaces/" + encPath(ns) + "/pods";
        JsonNode list = safeNode(K8sHttpClient.getJSON(conn, path + "?limit=" + MAX_PODS));
        JsonNode items = list.path("items");
        if (items.isArray()) {
            for (JsonNode it : items) {
                res.total++;
                if (res.rows.size() >= MAX_PODS) {
                    res.truncated = true;
                    continue;
                }
                List<ContainerStatus> statuses = containerStatuses(it.path("status").get("containerStatuses"));
                int ready = 0;
                int restarts = 0;
                for (ContainerStatus cs : statuses) {
                    if (cs.ready) {
                        ready++;
                    }
                    restarts += cs.restartCount;
                }
                String phase = text(it.path("status"), "phase");
                String effective = podStatus(phase, statuses);
                if (effective.trim().isEmpty()) {
                    effective = "Unknown";
                }
                res.addRow(
                        text(it.path("metadata"), "namespace"),
                        text(it.path("metadata"), "name"),
                        zhPodStatus(effective),
                        ready + "/" + statuses.size(),
                        String.valueOf(restarts),
                        fallback(text(it.path("spec"), "nodeName"), "—"),
                        fallback(text(it.path("status"), "podIP"), "—"));
            }
        }
        if (!text(list.path("metadata"), "continue").isEmpty()) {
            res.truncated = true;
        }
        return res;
    }

    /** 查询事件列表（可按对象名过滤），按事件时间倒序排列。 */
    public ContainerQueryResult queryEvents(String cluster, String namespace, String name) {
        K8sHttpClient.Conn conn = conn(cluster);
        String ns = namespace == null ? "" : namespace;
        ContainerQueryResult res = newResult(KIND_EVENTS, cluster, ns,
                List.of("时间", "类型", "对象", "原因", "次数", "内容"));
        String path = ns.isEmpty()
                ? "/api/v1/events"
                : "/api/v1/namespaces/" + encPath(ns) + "/events";
        Map<String, String> q = new TreeMap<>();
        q.put("limit", String.valueOf(MAX_EVENTS));
        if (name != null && !name.isEmpty()) {
            q.put("fieldSelector", "involvedObject.name=" + name);
        }
        JsonNode list = safeNode(K8sHttpClient.getJSON(conn, path + "?" + query(q)));
        List<JsonNode> items = new ArrayList<>();
        JsonNode rawItems = list.path("items");
        if (rawItems.isArray()) {
            rawItems.forEach(items::add);
        }
        // 稳定排序：按事件时间倒序
        Collections.sort(items, (a, b) -> eventTime(b).compareTo(eventTime(a)));
        for (JsonNode it : items) {
            res.total++;
            if (res.rows.size() >= MAX_EVENTS) {
                res.truncated = true;
                continue;
            }
            JsonNode involved = it.path("involvedObject");
            String obj = text(involved, "kind") + "/" + text(involved, "name");
            res.addRow(
                    formatK8sTime(eventTime(it)),
                    fallback(text(it, "type"), "—"),
                    obj,
                    fallback(text(it, "reason"), "—"),
                    String.valueOf(intField(it, "count")),
                    truncateLine(text(it, "message"), 300));
        }
        if (!text(list.path("metadata"), "continue").isEmpty()) {
            res.truncated = true;
        }
        return res;
    }

    /** 取事件时间：依次尝试 lastTimestamp / eventTime / firstTimestamp。 */
    private static String eventTime(JsonNode e) {
        for (String field : List.of("lastTimestamp", "eventTime", "firstTimestamp")) {
            String v = text(e, field);
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    /** 拉取 Pod 日志（支持容器名、行数与时间窗），超长行与超限字节做截断。 */
    public ContainerQueryResult queryLogs(String cluster, String namespace, String pod,
                                          String container, int tailLines, int sinceSeconds) {
        K8sHttpClient.Conn conn = conn(cluster);
        String ns = namespace == null ? "" : namespace;
        String containerName = container == null ? "" : container;
        ContainerQueryResult res = newResult(KIND_LOGS, cluster, ns, List.of("日志"));
        Map<String, String> q = new TreeMap<>();
        q.put("tailLines", String.valueOf(tailLines));
        if (sinceSeconds > 0) {
            q.put("sinceSeconds", String.valueOf(sinceSeconds));
        }
        if (!containerName.isEmpty()) {
            q.put("container", containerName);
        }
        String path = "/api/v1/namespaces/" + encPath(ns) + "/pods/" + encPath(pod)
                + "/log?" + query(q);
        K8sHttpClient.TextResult tr = K8sHttpClient.getText(conn, path, MAX_LOG_BYTES);
        String text = tr.text();
        if (tr.overflow()) {
            int idx = text.lastIndexOf('\n');
            text = idx >= 0 ? text.substring(0, idx) : "";
        }
        int clipped = 0;
        String trimmed = text;
        while (trimmed.endsWith("\n")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.isEmpty()) {
            for (String line : trimmed.split("\n", -1)) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                String shortLine = truncateLine(line, LOG_LINE_MAX_RUNES);
                if (!shortLine.equals(line)) {
                    clipped++;
                }
                res.addRow(shortLine);
            }
        }
        res.total = res.rows.size();
        if (tr.overflow() || res.total >= tailLines) {
            res.truncated = true;
        }
        String scope = "Pod " + ns + "/" + pod;
        if (!containerName.isEmpty()) {
            scope += " · 容器 " + containerName;
        } else {
            scope += " · 第一个容器";
        }
        String notice = scope + " · 最近 " + tailLines + " 行";
        if (sinceSeconds > 0) {
            notice += "（时间窗 " + sinceSeconds + " 秒）";
        }
        if (res.truncated) {
            notice += "；已达上限，更早的日志未拉取";
        }
        if (clipped > 0) {
            notice += "；" + clipped + " 行因过长被截断";
        }
        res.notice = notice;
        return res;
    }

    // ---- 单对象详情（白名单投影） ----

    /** 查询单个对象详情并按资源类型做白名单投影。 */
    public ContainerQueryResult queryObject(String cluster, String namespace, String resource, String name) {
        K8sHttpClient.Conn conn = conn(cluster);
        ContainerQueryResult res = newResult(KIND_OBJECT, cluster, namespace, List.of("字段", "值"));
        res.addRow("资源", resource + "/" + name);
        String path = objectPath(resource, namespace, name);
        if (path == null) {
            throw new K8sProxyException("不支持的资源类型 \"" + resource + "\"");
        }
        JsonNode raw = safeNode(K8sHttpClient.getJSON(conn, path));
        switch (resource) {
            case "pods" -> projectPod(raw, res);
            case "deployments", "statefulsets", "daemonsets" -> projectWorkload(raw, res);
            case "jobs" -> projectJob(raw, res);
            case "services" -> projectService(raw, res);
            case "configmaps" -> projectConfigMap(raw, res);
            default -> {
            }
        }
        return res;
    }

    /** 根据资源类型拼接 apiserver 对象路径，不支持的类型返回 null。 */
    private static String objectPath(String resource, String namespace, String name) {
        String esc = encPath(namespace);
        String escName = encPath(name);
        return switch (resource) {
            case "pods" -> "/api/v1/namespaces/" + esc + "/pods/" + escName;
            case "services" -> "/api/v1/namespaces/" + esc + "/services/" + escName;
            case "configmaps" -> "/api/v1/namespaces/" + esc + "/configmaps/" + escName;
            case "deployments" -> "/apis/apps/v1/namespaces/" + esc + "/deployments/" + escName;
            case "statefulsets" -> "/apis/apps/v1/namespaces/" + esc + "/statefulsets/" + escName;
            case "daemonsets" -> "/apis/apps/v1/namespaces/" + esc + "/daemonsets/" + escName;
            case "jobs" -> "/apis/batch/v1/namespaces/" + esc + "/jobs/" + escName;
            default -> null;
        };
    }

    /** 投影 Pod 详情：容器镜像、状态、环境变量名与条件。 */
    private static void projectPod(JsonNode raw, ContainerQueryResult res) {
        JsonNode meta = raw.path("metadata");
        JsonNode spec = raw.path("spec");
        JsonNode status = raw.path("status");
        res.addRow("命名空间", text(meta, "namespace"));
        res.addRow("创建时间", formatK8sTime(text(meta, "creationTimestamp")));
        res.addRow("标签", joinMap(meta.get("labels")));
        res.addRow("节点", text(spec, "nodeName"));
        List<ContainerStatus> cstatus = containerStatuses(status.get("containerStatuses"));
        res.addRow("Pod IP", text(status, "podIP"));
        res.addRow("状态", zhPodStatus(fallback(podStatus(text(status, "phase"), cstatus), "—")));
        res.addRow("QoS", text(status, "qosClass"));
        for (String field : List.of("containers", "initContainers")) {
            JsonNode list = spec.get(field);
            if (list != null && list.isArray()) {
                for (JsonNode it : list) {
                    res.addRow(field, text(it, "name") + " → " + text(it, "image"));
                }
            }
        }
        for (ContainerStatus c : cstatus) {
            res.addRow("容器状态", containerStatusText(c));
        }
        appendEnvNames(res, spec, "containers", "容器环境变量名");
        appendConditions(res, status);
        appendNotice(res, "环境变量只返回变量名，不返回值；密钥类字段不下发");
    }

    /** 投影工作负载详情：副本数、容器镜像与条件。 */
    private static void projectWorkload(JsonNode raw, ContainerQueryResult res) {
        JsonNode meta = raw.path("metadata");
        JsonNode spec = raw.path("spec");
        JsonNode status = raw.path("status");
        res.addRow("命名空间", text(meta, "namespace"));
        res.addRow("创建时间", formatK8sTime(text(meta, "creationTimestamp")));
        res.addRow("标签", joinMap(meta.get("labels")));
        res.addRow("期望副本", text(spec, "replicas"));
        res.addRow("就绪副本", text(status, "readyReplicas"));
        res.addRow("可用副本", text(status, "availableReplicas"));
        res.addRow("更新副本", text(status, "updatedReplicas"));
        JsonNode tmplSpec = spec.path("template").path("spec");
        for (String field : List.of("containers", "initContainers")) {
            JsonNode list = tmplSpec.get(field);
            if (list != null && list.isArray()) {
                for (JsonNode it : list) {
                    res.addRow(field, text(it, "name") + " → " + text(it, "image"));
                }
            }
        }
        appendConditions(res, status);
    }

    /** 投影 Job 详情：活跃/成功/失败数与时间。 */
    private static void projectJob(JsonNode raw, ContainerQueryResult res) {
        JsonNode meta = raw.path("metadata");
        JsonNode status = raw.path("status");
        res.addRow("命名空间", text(meta, "namespace"));
        res.addRow("创建时间", formatK8sTime(text(meta, "creationTimestamp")));
        res.addRow("活跃", text(status, "active"));
        res.addRow("成功", text(status, "succeeded"));
        res.addRow("失败", text(status, "failed"));
        res.addRow("开始时间", formatK8sTime(text(status, "startTime")));
        res.addRow("完成时间", formatK8sTime(text(status, "completionTime")));
        appendConditions(res, status);
    }

    /** 投影 Service 详情：类型、ClusterIP、选择器与端口。 */
    private static void projectService(JsonNode raw, ContainerQueryResult res) {
        JsonNode meta = raw.path("metadata");
        JsonNode spec = raw.path("spec");
        res.addRow("命名空间", text(meta, "namespace"));
        res.addRow("类型", text(spec, "type"));
        res.addRow("ClusterIP", text(spec, "clusterIP"));
        res.addRow("选择器", joinMap(spec.get("selector")));
        JsonNode ports = spec.get("ports");
        if (ports != null && ports.isArray()) {
            for (JsonNode p : ports) {
                res.addRow("端口", text(p, "name") + ":" + text(p, "port") + "/"
                        + fallback(text(p, "protocol"), "TCP"));
            }
        }
    }

    /** 投影 ConfigMap 详情：仅返回键名，不返回值。 */
    private static void projectConfigMap(JsonNode raw, ContainerQueryResult res) {
        JsonNode meta = raw.path("metadata");
        JsonNode data = raw.get("data");
        JsonNode binary = raw.get("binaryData");
        res.addRow("命名空间", text(meta, "namespace"));
        if (data != null && data.isObject()) {
            List<String> keys = new ArrayList<>();
            data.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            for (String k : keys) {
                res.addRow("配置键", k);
            }
        }
        if (binary != null && binary.isObject()) {
            List<String> keys = new ArrayList<>();
            binary.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            for (String k : keys) {
                res.addRow("二进制键", k);
            }
        }
        appendNotice(res, "ConfigMap 只返回键名，不返回值（内容可能含凭据）");
    }

    /** 追加容器环境变量名列表（不含值）。 */
    private static void appendEnvNames(ContainerQueryResult res, JsonNode spec, String field, String label) {
        JsonNode list = spec.get(field);
        if (list == null || !list.isArray()) {
            return;
        }
        for (JsonNode c : list) {
            JsonNode envs = c.get("env");
            if (envs == null || !envs.isArray()) {
                continue;
            }
            List<String> names = new ArrayList<>();
            for (JsonNode e : envs) {
                String n = text(e, "name");
                if (!n.isEmpty()) {
                    names.add(n);
                }
            }
            if (!names.isEmpty()) {
                res.addRow(label, text(c, "name") + ": " + String.join(", ", names));
            }
        }
    }

    /** 追加对象 conditions 条件行。 */
    private static void appendConditions(ContainerQueryResult res, JsonNode status) {
        JsonNode conds = status.get("conditions");
        if (conds == null || !conds.isArray()) {
            return;
        }
        for (JsonNode c : conds) {
            res.addRow("条件", text(c, "type") + "=" + text(c, "status") + " "
                    + truncateLine(text(c, "message"), 160));
        }
    }

    // ---- 写操作 ----

    /** 通过 patch template 注解触发工作负载滚动重启。 */
    public ContainerQueryResult restartWorkload(String cluster, String namespace, String kind, String name) {
        String resource = workloadResource(kind);
        if (resource == null) {
            throw new K8sProxyException("不支持的工作负载类型: \"" + kind
                    + "\"（可选 Deployment / StatefulSet / DaemonSet）");
        }
        K8sHttpClient.Conn conn = conn(cluster);
        String now = java.time.format.DateTimeFormatter.ISO_INSTANT.format(
                Instant.now().truncatedTo(ChronoUnit.SECONDS));
        ObjectNode annotations = JsonNodeFactoryHolder.OBJECT.objectNode();
        annotations.put("kubectl.kubernetes.io/restartedAt", now);
        ObjectNode metadata = JsonNodeFactoryHolder.OBJECT.objectNode();
        metadata.set("annotations", annotations);
        ObjectNode template = JsonNodeFactoryHolder.OBJECT.objectNode();
        template.set("metadata", metadata);
        ObjectNode spec = JsonNodeFactoryHolder.OBJECT.objectNode();
        spec.set("template", template);
        ObjectNode patch = JsonNodeFactoryHolder.OBJECT.objectNode();
        patch.set("spec", spec);
        String path = "/apis/apps/v1/namespaces/" + encPath(namespace) + "/" + resource + "/" + encPath(name);
        K8sHttpClient.doJSON(conn, "PATCH", path, "application/merge-patch+json", patch);
        ContainerQueryResult res = newResult(KIND_RESTART, cluster, namespace, List.of("结果"));
        res.addRow("已重启 " + kind + "/" + name + "（滚动重启，服务不中断）");
        return res;
    }

    /** 调整 Deployment/StatefulSet 副本数（DaemonSet 不支持）。 */
    public ContainerQueryResult scaleWorkload(String cluster, String namespace, String kind, String name, int replicas) {
        String resource = workloadResource(kind);
        if (resource == null) {
            throw new K8sProxyException("不支持的工作负载类型: \"" + kind
                    + "\"（可选 Deployment / StatefulSet）");
        }
        if ("daemonsets".equals(resource)) {
            throw new K8sProxyException("DaemonSet 的副本数由节点数决定，不支持扩缩容");
        }
        if (replicas < 0 || replicas > MAX_REPLICAS) {
            throw new K8sProxyException("副本数必须在 0 到 " + MAX_REPLICAS + " 之间");
        }
        K8sHttpClient.Conn conn = conn(cluster);
        ObjectNode spec = JsonNodeFactoryHolder.OBJECT.objectNode();
        spec.put("replicas", replicas);
        ObjectNode patch = JsonNodeFactoryHolder.OBJECT.objectNode();
        patch.set("spec", spec);
        String path = "/apis/apps/v1/namespaces/" + encPath(namespace) + "/" + resource
                + "/" + encPath(name) + "/scale";
        K8sHttpClient.doJSON(conn, "PATCH", path, "application/merge-patch+json", patch);
        ContainerQueryResult res = newResult(KIND_SCALE, cluster, namespace, List.of("结果"));
        res.addRow("已把 " + kind + "/" + name + " 的副本数调整为 " + replicas);
        return res;
    }

    /** 删除 Pod（由控制器按副本数重建）。 */
    public ContainerQueryResult deletePod(String cluster, String namespace, String name) {
        K8sHttpClient.Conn conn = conn(cluster);
        String path = "/api/v1/namespaces/" + encPath(namespace) + "/pods/" + encPath(name);
        K8sHttpClient.doJSON(conn, "DELETE", path, "", null);
        ContainerQueryResult res = newResult(KIND_DELETE, cluster, namespace, List.of("结果"));
        res.addRow("已删除 Pod " + name + "（控制器会重建它）");
        return res;
    }

    /** 工作负载类型名归一化为资源路径段（不支持返回 null）。 */
    private static String workloadResource(String kind) {
        return switch (kind == null ? "" : kind.trim().toLowerCase()) {
            case "deployment", "deployments" -> "deployments";
            case "statefulset", "statefulsets" -> "statefulsets";
            case "daemonset", "daemonsets" -> "daemonsets";
            default -> null;
        };
    }

    /** 持有共享 JsonNodeFactory 的占位类。 */
    private static final class JsonNodeFactoryHolder {
        /** 共享 JSON 节点工厂。 */
        static final com.fasterxml.jackson.databind.node.JsonNodeFactory OBJECT =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
    }

    // ---- 容器状态与 Pod 有效状态 ----

    /**
     * 容器状态摘要。
     *
     * @param name             容器名
     * @param ready            是否就绪
     * @param restartCount     重启次数
     * @param waitingReason    等待原因
     * @param terminatedReason 终止原因
     * @param terminated       是否已终止
     * @param exitCode         退出码
     */
    private record ContainerStatus(String name, boolean ready, int restartCount,
                                   String waitingReason, String terminatedReason,
                                   boolean terminated, int exitCode) {
    }

    /** 解析 containerStatuses 数组。 */
    private static List<ContainerStatus> containerStatuses(JsonNode arr) {
        List<ContainerStatus> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode c : arr) {
            JsonNode state = c.path("state");
            JsonNode waiting = state.get("waiting");
            JsonNode terminated = state.get("terminated");
            String waitingReason = waiting != null && waiting.isObject() ? text(waiting, "reason") : "";
            boolean hasTerminated = terminated != null && terminated.isObject();
            String terminatedReason = hasTerminated ? text(terminated, "reason") : "";
            int exitCode = hasTerminated ? intField(terminated, "exitCode") : 0;
            out.add(new ContainerStatus(
                    text(c, "name"),
                    c.path("ready").asBoolean(false),
                    intField(c, "restartCount"),
                    waitingReason,
                    terminatedReason,
                    hasTerminated,
                    exitCode));
        }
        return out;
    }

    /** 计算 Pod 有效状态：优先容器等待原因，其次终止原因/退出码，最后回退 phase。 */
    static String podStatus(String phase, List<ContainerStatus> statuses) {
        for (ContainerStatus c : statuses) {
            String r = trim(c.waitingReason);
            if (!r.isEmpty()) {
                return r;
            }
        }
        for (ContainerStatus c : statuses) {
            if (!c.terminated) {
                continue;
            }
            String r = trim(c.terminatedReason);
            if (!r.isEmpty()) {
                return r;
            }
            if (c.exitCode != 0) {
                return "Error";
            }
            return "Completed";
        }
        return phase == null ? "" : phase;
    }

    /** 将 Pod 状态翻译为中文，未收录的原样返回。 */
    static String zhPodStatus(String s) {
        return POD_STATUS_ZH.getOrDefault(s, s);
    }

    /** 格式化单个容器状态文本。 */
    private static String containerStatusText(ContainerStatus c) {
        String state = "Running";
        String waiting = trim(c.waitingReason);
        if (!waiting.isEmpty()) {
            state = waiting;
        } else if (c.terminated) {
            String terminated = trim(c.terminatedReason);
            if (!terminated.isEmpty()) {
                state = terminated;
            } else if (c.exitCode != 0) {
                state = "Error";
            } else {
                state = "Completed";
            }
        }
        String s = c.name + ": " + state;
        if (c.restartCount > 0) {
            s += "（重启 " + c.restartCount + " 次）";
        }
        return s;
    }

    // ---- 小工具 ----

    /** 创建带命名空间的结果对象。 */
    private static ContainerQueryResult newResult(String kind, String cluster, String namespace,
                                                  List<String> columns) {
        ContainerQueryResult r = ContainerQueryResult.create(kind, cluster, columns);
        r.namespace = namespace;
        return r;
    }

    /** null 转 MissingNode，便于链式 path 访问。 */
    private static JsonNode safeNode(JsonNode n) {
        return n == null ? MissingNode.getInstance() : n;
    }

    /** 读取 JSON 字段文本（缺失返回空串）。 */
    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        return str(node.get(field));
    }

    /** 将 JSON 节点转为文本（整数型数字不带小数点）。 */
    private static String str(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) {
            return "";
        }
        if (v.isTextual()) {
            return v.asText();
        }
        if (v.isBoolean()) {
            return v.asBoolean() ? "true" : "false";
        }
        if (v.isNumber()) {
            double d = v.asDouble();
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)
                    && Math.abs(d) < 9.007199254740992E15) {
                return String.valueOf((long) d);
            }
            return v.asText();
        }
        return v.toString();
    }

    /** 读取 JSON 字段整数（缺失返回 0）。 */
    private static int intField(JsonNode node, String field) {
        if (node == null) {
            return 0;
        }
        return node.path(field).asInt(0);
    }

    /** 空值回退到默认值。 */
    private static String fallback(String v, String def) {
        if (v == null || v.trim().isEmpty()) {
            return def;
        }
        return v;
    }

    /** null 安全去空白。 */
    private static String trim(String v) {
        return v == null ? "" : v.trim();
    }

    /** 将 JSON 对象格式化为 key=value 排序串（空返回 —）。 */
    private static String joinMap(JsonNode v) {
        if (v == null || !v.isObject() || v.size() == 0) {
            return "—";
        }
        List<String> parts = new ArrayList<>();
        v.fieldNames().forEachRemaining(k -> parts.add(k + "=" + str(v.get(k))));
        Collections.sort(parts);
        return String.join(", ", parts);
    }

    /** 按码点截断单行文本并追加省略号。 */
    static String truncateLine(String s, int max) {
        if (s == null) {
            return "";
        }
        int cp = s.codePointCount(0, s.length());
        if (cp <= max) {
            return s;
        }
        int end = s.offsetByCodePoints(0, max);
        return s.substring(0, end) + "…";
    }

    /** 将 ISO 时间格式化为 yyyy-MM-dd HH:mm:ss（空值返回 —）。 */
    static String formatK8sTime(String s) {
        if (s == null || s.isEmpty() || "<nil>".equals(s)) {
            return "—";
        }
        if (s.length() >= 19 && s.charAt(4) == '-' && s.charAt(10) == 'T') {
            return s.substring(0, 10) + " " + s.substring(11, 19);
        }
        return s;
    }

    /** 追加 notice 文本（分号分隔）。 */
    private static void appendNotice(ContainerQueryResult res, String add) {
        if (res.notice == null || res.notice.isEmpty()) {
            res.notice = add;
        } else {
            res.notice = res.notice + "；" + add;
        }
    }

    /** URL 路径段编码（空格转 %20）。 */
    private static String encPath(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 拼接 URL 查询串。 */
    private static String query(Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return out.toString();
    }
}
