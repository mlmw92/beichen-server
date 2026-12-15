package com.inspur.beichen.container;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Docker 管理面：端点清单来自 Agent 上报的 {@code dockerEndpoints}，读写由 Server 直连 daemon。
 * 响应与错误信息都不包含 daemon 地址。
 */
public class DockerService {

    /**
     * Docker 端点对外视图（不含 daemon 地址）。
     *
     * @param node       节点
     * @param name       端点名
     * @param reachable  是否可达
     * @param unixSocket 是否 unix socket 地址
     */
    public record EndpointView(String node, String name, boolean reachable, boolean unixSocket) {
    }

    /** Docker daemon 直连失败异常。 */
    public static class DockerProxyException extends RuntimeException {
        /** 使用错误信息构造异常。 */
        public DockerProxyException(String message) {
            super(message);
        }
    }

    /** JSON 解析器。 */
    private static final ObjectMapper OM = new ObjectMapper();
    /** 只读请求超时。 */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    /** 写请求超时。 */
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(60);
    /** 容器列表上限。 */
    private static final int MAX_CONTAINERS = 500;
    /** 镜像列表上限。 */
    private static final int MAX_IMAGES = 500;
    /** 日志响应字节上限。 */
    private static final int MAX_LOG_BYTES = 96 << 10;
    /** 单行日志最大码点数。 */
    private static final int MAX_LOG_LINE_RUNES = 500;
    /** 允许展示的标签前缀白名单。 */
    private static final List<String> LABEL_WHITELIST = List.of(
            "com.docker.compose.project",
            "com.docker.compose.service",
            "com.docker.compose.version",
            "com.docker.compose.config-hash",
            "org.opencontainers.image.",
            "maintainer");
    /** 时间格式化器。 */
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** Docker HTTP 客户端。 */
    private final DockerHttpClient http = new DockerHttpClient();

    /** 创建 DockerService 实例，接收NodeRegistry。 */
    public DockerService(NodeRegistry nodes) {
        this.nodes = nodes;
    }

    // ---- 端点 ----

    /** 汇总各节点 Agent 上报的 Docker 端点，按主体数据范围过滤。 */
    public List<EndpointView> endpoints(AuthPrincipal p) {
        List<EndpointView> out = new ArrayList<>();
        if (nodes == null) {
            return out;
        }
        for (Node n : nodes.listHostNodes()) {
            ReportPayload payload = nodes.lastPayload(n.hostname);
            if (payload == null || payload.dockerEndpoints == null) {
                continue;
            }
            for (ReportPayload.DockerEndpoint ep : payload.dockerEndpoints) {
                if (ep == null || ep.name == null || ep.name.isBlank()) {
                    continue;
                }
                String node = ep.node == null || ep.node.isBlank() ? n.hostname : ep.node;
                if (!canAccess(p, node)) {
                    continue;
                }
                String addr = ep.addr == null ? "" : ep.addr.trim();
                out.add(new EndpointView(node, ep.name, ep.reachable, addr.startsWith("unix://")));
            }
        }
        out.sort(Comparator.comparing(EndpointView::node).thenComparing(EndpointView::name));
        return out;
    }

    /** 按节点与端点名查找最近上报的 Docker 端点。 */
    public Optional<DockerEndpoint> resolve(String node, String name) {
        if (nodes == null || node == null || name == null) {
            return Optional.empty();
        }
        for (Node n : nodes.listHostNodes()) {
            ReportPayload payload = nodes.lastPayload(n.hostname);
            if (payload == null || payload.dockerEndpoints == null) {
                continue;
            }
            for (ReportPayload.DockerEndpoint ep : payload.dockerEndpoints) {
                if (ep == null || ep.name == null) {
                    continue;
                }
                String epNode = ep.node == null || ep.node.isBlank() ? n.hostname : ep.node;
                if (node.equals(epNode) && name.equals(ep.name)) {
                    return Optional.of(new DockerEndpoint(epNode, ep.name,
                            ep.addr == null ? "" : ep.addr.trim(), ep.reachable));
                }
            }
        }
        return Optional.empty();
    }

    /** 判断端点是否在主体可访问范围内。 */
    public boolean inScope(AuthPrincipal p, DockerEndpoint ep) {
        return canAccess(p, ep.node());
    }

    /** 全局主体或节点所属分组对主体开放时允许访问。 */
    private boolean canAccess(AuthPrincipal p, String node) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        if (nodes == null) {
            return false;
        }
        Node n = nodes.get(node).orElse(null);
        return n != null && p.canAccessGroup(n.group);
    }

    // ---- 只读查询 ----

    /** 查询 daemon 信息并整理为键值行。 */
    public ContainerQueryResult info(DockerEndpoint ep) {
        JsonNode info = getJson(ep, "/info");
        ContainerQueryResult res = ContainerQueryResult.create("docker.info", ep.name(), List.of("项目", "值"));
        res.addRow("引擎版本", fallback(text(info, "ServerVersion"), "—"));
        res.addRow("API 版本", fallback(text(info, "ApiVersion"), "—"));
        res.addRow("操作系统", fallback(text(info, "OperatingSystem"), "—"));
        res.addRow("内核版本", fallback(text(info, "KernelVersion"), "—"));
        res.addRow("存储驱动", fallback(text(info, "Driver"), "—"));
        res.addRow("数据目录", fallback(text(info, "DockerRootDir"), "—"));
        res.addRow("CPU 核数", String.valueOf(intVal(info, "NCPU")));
        res.addRow("内存总量", humanBytes(longVal(info, "MemTotal")));
        res.addRow("容器总数", String.valueOf(intVal(info, "Containers")));
        res.addRow("运行中", String.valueOf(intVal(info, "ContainersRunning")));
        res.addRow("已暂停", String.valueOf(intVal(info, "ContainersPaused")));
        res.addRow("已停止", String.valueOf(intVal(info, "ContainersStopped")));
        res.addRow("镜像数", String.valueOf(intVal(info, "Images")));
        res.total = res.rows.size();
        return res;
    }

    /** 查询容器列表（受上限截断）。 */
    public ContainerQueryResult containers(DockerEndpoint ep, boolean all) {
        JsonNode list = getJson(ep, "/containers/json?all=" + all);
        ContainerQueryResult res = ContainerQueryResult.create("docker.containers", ep.name(),
                List.of("名称", "状态", "镜像", "端口", "创建时间", "ID"));
        if (!list.isArray()) {
            list = OM.createArrayNode();
        }
        res.total = list.size();
        for (JsonNode it : list) {
            if (res.rows.size() >= MAX_CONTAINERS) {
                res.truncated = true;
                break;
            }
            String name = "";
            JsonNode names = it.get("Names");
            if (names != null && names.isArray() && names.size() > 0) {
                name = names.get(0).asText("");
            }
            if (name.startsWith("/")) {
                name = name.substring(1);
            }
            res.addRow(
                    name,
                    fallback(text(it, "Status"), fallback(text(it, "State"), "—")),
                    fallback(text(it, "Image"), "—"),
                    fallback(formatPorts(it.get("Ports")), "—"),
                    formatUnixSeconds(longVal(it, "Created")),
                    shortID(text(it, "Id")));
        }
        if (!all) {
            res.notice = "只显示运行中的容器（包含已停止 = false）";
        }
        return res;
    }

    /** 查询容器详情并做白名单投影（环境变量只显示名称、标签只显示白名单键）。 */
    public ContainerQueryResult inspect(DockerEndpoint ep, String id) {
        JsonNode obj = getJson(ep, "/containers/" + urlPath(id) + "/json");
        ContainerQueryResult res = ContainerQueryResult.create("docker.inspect", ep.name(), List.of("项目", "值"));
        JsonNode state = obj.path("State");
        JsonNode config = obj.path("Config");
        JsonNode host = obj.path("HostConfig");
        JsonNode net = obj.path("NetworkSettings");

        String name = text(obj, "Name");
        if (name.isEmpty()) {
            name = id;
        }
        if (name.startsWith("/")) {
            name = name.substring(1);
        }
        res.addRow("名称", name);
        res.addRow("ID", shortID(text(obj, "Id")));
        res.addRow("镜像", fallback(text(config, "Image"), fallback(text(obj, "Image"), "—")));
        res.addRow("状态", stateText(text(state, "Status"), state.get("Health")));
        res.addRow("启动时间", fallback(text(state, "StartedAt"), "—"));
        String finished = text(state, "FinishedAt");
        if (!finished.isEmpty() && !finished.startsWith("0001-")) {
            res.addRow("退出时间", finished);
            res.addRow("退出码", String.valueOf(intVal(state, "ExitCode")));
        }
        res.addRow("重启次数", String.valueOf(intVal(state, "RestartCount")));
        res.addRow("PID", String.valueOf(intVal(state, "Pid")));
        res.addRow("主机名", fallback(text(config, "Hostname"), "—"));
        res.addRow("运行用户", fallback(text(config, "User"), "root（未指定）"));
        res.addRow("工作目录", fallback(text(config, "WorkingDir"), "—"));
        List<String> cmd = new ArrayList<>();
        appendTexts(cmd, config.get("Entrypoint"));
        appendTexts(cmd, config.get("Cmd"));
        res.addRow("入口命令", truncate(String.join(" ", cmd), 300));
        JsonNode restart = host.path("RestartPolicy");
        res.addRow("重启策略", restartPolicyText(text(restart, "Name"), intVal(restart, "MaximumRetryCount")));
        res.addRow("特权模式", boolText(host.path("Privileged").asBoolean(false)));
        res.addRow("网络模式", fallback(text(host, "NetworkMode"), "—"));
        res.addRow("端口映射", fallback(inspectPorts(net.get("Ports")), "—"));
        res.addRow("网络", fallback(inspectNetworks(net.get("Networks")), "—"));
        res.addRow("挂载", fallback(inspectMounts(obj.get("Mounts"), host.get("Binds")), "—"));
        res.addRow("环境变量（仅名称）", fallback(envNames(config.get("Env")), "—"));
        res.addRow("标签（白名单）", fallback(whitelistedLabels(config.get("Labels")), "—"));
        res.total = res.rows.size();
        res.notice = "环境变量只给名称、不给值；标签只给来源类白名单键——详情是白名单投影，不是原始 inspect JSON";
        return res;
    }

    /** 拉取容器日志：解复用 Docker 多路复用流，截断到字节/行数上限。 */
    public ContainerQueryResult logs(DockerEndpoint ep, String id, int tailLines, int sinceSeconds) {
        Map<String, String> q = new TreeMap<>();
        q.put("stdout", "true");
        q.put("stderr", "true");
        q.put("tail", String.valueOf(tailLines));
        if (sinceSeconds > 0) {
            q.put("since", String.valueOf(Instant.now().getEpochSecond() - sinceSeconds));
        }
        byte[] raw = getRaw(ep, "/containers/" + urlPath(id) + "/logs?" + query(q));
        ContainerQueryResult res = ContainerQueryResult.create("docker.logs", ep.name(), List.of("日志"));
        boolean overflow = false;
        byte[] demuxed = demuxLogs(raw);
        if (demuxed.length > MAX_LOG_BYTES) {
            demuxed = java.util.Arrays.copyOf(demuxed, MAX_LOG_BYTES);
            overflow = true;
        }
        String text = new String(demuxed, StandardCharsets.UTF_8);
        if (overflow) {
            int idx = text.lastIndexOf('\n');
            text = idx >= 0 ? text.substring(0, idx) : "";
        }
        while (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        if (!text.isEmpty()) {
            for (String line : text.split("\n", -1)) {
                String clean = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                res.addRow(truncate(clean, MAX_LOG_LINE_RUNES));
            }
        }
        res.total = res.rows.size();
        if (overflow || res.rows.size() >= tailLines) {
            res.truncated = true;
        }
        String notice = "最近 " + tailLines + " 行";
        if (sinceSeconds > 0) {
            notice += "，时间窗 " + sinceSeconds + " 秒";
        }
        if (res.truncated) {
            notice += "；更早的日志未拉取（平台不提供全量下载）";
        }
        res.notice = notice;
        return res;
    }

    /** 查询镜像列表（受上限截断，统计悬空镜像）。 */
    public ContainerQueryResult images(DockerEndpoint ep) {
        JsonNode list = getJson(ep, "/images/json");
        ContainerQueryResult res = ContainerQueryResult.create("docker.images", ep.name(),
                List.of("仓库标签", "镜像 ID", "大小", "创建时间"));
        if (!list.isArray()) {
            list = OM.createArrayNode();
        }
        res.total = list.size();
        int dangling = 0;
        for (JsonNode it : list) {
            if (res.rows.size() >= MAX_IMAGES) {
                res.truncated = true;
                break;
            }
            String tag = imageTag(it.get("RepoTags"));
            if ("<none>:<none>".equals(tag)) {
                dangling++;
            }
            res.addRow(tag, shortID(text(it, "Id")), humanBytes(longVal(it, "Size")),
                    formatUnixSeconds(longVal(it, "Created")));
        }
        if (dangling > 0) {
            res.notice = "其中 " + dangling + " 个是悬空镜像（无标签）";
        }
        return res;
    }

    // ---- 写操作 ----

    /** 启动容器。 */
    public ContainerQueryResult start(DockerEndpoint ep, String id) {
        return lifecycle(ep, "docker.start", id, "start", 0, "已启动");
    }

    /** 停止容器。 */
    public ContainerQueryResult stop(DockerEndpoint ep, String id, int timeout) {
        return lifecycle(ep, "docker.stop", id, "stop", timeout, "已停止");
    }

    /** 重启容器。 */
    public ContainerQueryResult restart(DockerEndpoint ep, String id, int timeout) {
        return lifecycle(ep, "docker.restart", id, "restart", timeout, "已重启");
    }

    /** 执行容器生命周期动作（timeout>0 时附加 t 参数）。 */
    private ContainerQueryResult lifecycle(DockerEndpoint ep, String kind, String id, String action,
                                           int timeout, String label) {
        String path = "/containers/" + urlPath(id) + "/" + action;
        if (timeout > 0) {
            path += "?t=" + timeout;
        }
        write(ep, "POST", path);
        return writeResult(kind, ep.name(), label + " 容器 " + id);
    }

    /** 删除容器（不删卷）。 */
    public ContainerQueryResult removeContainer(DockerEndpoint ep, String id, boolean force) {
        write(ep, "DELETE", "/containers/" + urlPath(id) + "?force=" + force);
        return writeResult("docker.rm", ep.name(), "已删除容器 " + id + "（未删卷）");
    }

    /** 删除镜像。 */
    public ContainerQueryResult removeImage(DockerEndpoint ep, String id, boolean force) {
        write(ep, "DELETE", "/images/" + urlPath(id) + "?force=" + force);
        return writeResult("docker.image.rm", ep.name(), "已删除镜像 " + id);
    }

    /** 执行一条已批准的 Docker 写操作：按审批单里的 (node, endpoint) 重新解析端点。 */
    public ContainerQueryResult executeApproved(Map<String, String> params) {
        String node = params == null ? null : params.get("node");
        String endpoint = params == null ? null : params.get("endpoint");
        DockerEndpoint ep = resolve(node, endpoint)
                .orElseThrow(() -> new IllegalStateException(
                        "Docker 端点不存在：" + node + "/" + endpoint + "（Agent 可能已下线，或端点名已变更）"));
        String id = params.get("id");
        int timeout = parseIntSafe(params.get("timeout"));
        boolean force = Boolean.parseBoolean(params.getOrDefault("force", "false"));
        return switch (params.getOrDefault("action", "")) {
            case "start" -> start(ep, id);
            case "stop" -> stop(ep, id, timeout);
            case "restart" -> restart(ep, id, timeout);
            case "rm" -> removeContainer(ep, id, force);
            case "image.rm" -> removeImage(ep, id, force);
            default -> throw new IllegalStateException("未知的 Docker 写动作");
        };
    }

    /** 容错解析整数（非法或 null 返回 0）。 */
    private static int parseIntSafe(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 构造单行写操作结果。 */
    private ContainerQueryResult writeResult(String kind, String endpoint, String msg) {
        ContainerQueryResult res = ContainerQueryResult.create(kind, endpoint, List.of("结果"));
        res.addRow(msg);
        res.total = 1;
        return res;
    }

    // ---- 底层调用 ----

    /** 发送 GET 并解析 JSON 响应。 */
    private JsonNode getJson(DockerEndpoint ep, String path) {
        byte[] body = getRaw(ep, path);
        try {
            return OM.readTree(body);
        } catch (Exception e) {
            throw new DockerProxyException("解析 Docker 响应失败：" + e.getMessage());
        }
    }

    /** 发送 GET，非 2xx 抛 DockerProxyException。 */
    private byte[] getRaw(DockerEndpoint ep, String path) {
        DockerHttpClient.Response resp = http.call(ep, "GET", path, READ_TIMEOUT);
        if (resp.status() < 200 || resp.status() > 299) {
            throw new DockerProxyException(statusError(ep, resp.status(), resp.body()));
        }
        return resp.body();
    }

    /** 发送写请求，非 2xx 抛异常（304 给出状态未变提示）。 */
    private void write(DockerEndpoint ep, String method, String path) {
        DockerHttpClient.Response resp = http.call(ep, method, path, WRITE_TIMEOUT);
        if (resp.status() >= 200 && resp.status() <= 299) {
            return;
        }
        if (resp.status() == 304) {
            throw new DockerProxyException("目标已处于该状态（docker daemon 返回 304，例如容器已经在运行或已经停止）");
        }
        throw new DockerProxyException(statusError(ep, resp.status(), resp.body()));
    }

    /** 构造 daemon 状态码错误信息（截断响应体）。 */
    private static String statusError(DockerEndpoint ep, int status, byte[] body) {
        String msg = new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8).trim();
        if (msg.isEmpty()) {
            org.springframework.http.HttpStatus hs = org.springframework.http.HttpStatus.resolve(status);
            msg = hs == null ? "" : hs.getReasonPhrase();
        }
        return "docker daemon 返回 " + status + "（端点 " + ep.name() + "）：" + truncate(msg, 300);
    }

    // ---- 投影小工具 ----

    /** URL 路径段编码（空格转 %20）。 */
    private static String urlPath(String id) {
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 拼接 URL 查询串。 */
    private static String query(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    /** 解复用 Docker 日志多路复用流（8 字节头 + 负载）；格式不匹配时原样返回。 */
    private static byte[] demuxLogs(byte[] b) {
        if (b.length < 8) {
            return b;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(b.length);
        int i = 0;
        while (i + 8 <= b.length) {
            if ((b[i] & 0xff) > 2 || b[i + 1] != 0 || b[i + 2] != 0 || b[i + 3] != 0) {
                return b;
            }
            int size = ((b[i + 4] & 0xff) << 24) | ((b[i + 5] & 0xff) << 16)
                    | ((b[i + 6] & 0xff) << 8) | (b[i + 7] & 0xff);
            if (size < 0 || i + 8 + size > b.length) {
                return b;
            }
            out.write(b, i + 8, size);
            i += 8 + size;
        }
        if (i != b.length) {
            return b;
        }
        return out.toByteArray();
    }

    /** 拼接容器状态与健康检查信息。 */
    private static String stateText(String status, JsonNode health) {
        String s = fallback(status, "—");
        if (health == null || health.isNull() || health.isMissingNode()) {
            return s;
        }
        s += "（健康检查：" + fallback(text(health, "Status"), "未知");
        int streak = intVal(health, "FailingStreak");
        if (streak > 0) {
            s += "，连续失败 " + streak + " 次";
        }
        return s + "）";
    }

    /** 格式化重启策略文本。 */
    private static String restartPolicyText(String name, int maxRetry) {
        name = fallback(name, "no");
        if ("on-failure".equals(name) && maxRetry > 0) {
            return name + "（最多 " + maxRetry + " 次）";
        }
        return name;
    }

    /** 仅提取环境变量名称（按名称排序）。 */
    private static String envNames(JsonNode env) {
        if (env == null || !env.isArray()) {
            return "";
        }
        List<String> names = new ArrayList<>();
        for (JsonNode n : env) {
            String kv = n.asText("");
            int eq = kv.indexOf('=');
            String name = (eq >= 0 ? kv.substring(0, eq) : kv).trim();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        names.sort(String::compareTo);
        return String.join(", ", names);
    }

    /** 按白名单前缀过滤标签并格式化。 */
    private static String whitelistedLabels(JsonNode labels) {
        if (labels == null || !labels.isObject() || labels.size() == 0) {
            return "";
        }
        List<String> out = new ArrayList<>();
        labels.fields().forEachRemaining(e -> {
            String k = e.getKey();
            if (labelAllowed(k)) {
                out.add(k + "=" + truncate(e.getValue().asText(""), 80));
            }
        });
        out.sort(String::compareTo);
        return String.join(", ", out);
    }

    /** 判断标签键是否命中白名单前缀。 */
    private static boolean labelAllowed(String key) {
        for (String p : LABEL_WHITELIST) {
            if (key.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** 格式化挂载信息（优先 Mounts，回退 Binds）。 */
    private static String inspectMounts(JsonNode mounts, JsonNode binds) {
        List<String> parts = new ArrayList<>();
        if (mounts != null && mounts.isArray()) {
            for (JsonNode m : mounts) {
                parts.add(text(m, "Type") + " " + text(m, "Source") + " → " + text(m, "Destination")
                        + "（" + (m.path("RW").asBoolean(false) ? "读写" : "只读") + "）");
            }
        }
        if (parts.isEmpty() && binds != null && binds.isArray()) {
            for (JsonNode b : binds) {
                parts.add(b.asText(""));
            }
        }
        return String.join("；", parts);
    }

    /** 格式化详情中的端口映射。 */
    private static String inspectPorts(JsonNode ports) {
        if (ports == null || !ports.isObject() || ports.size() == 0) {
            return "";
        }
        List<String> keys = new ArrayList<>();
        ports.fieldNames().forEachRemaining(keys::add);
        keys.sort(String::compareTo);
        List<String> parts = new ArrayList<>();
        for (String containerPort : keys) {
            JsonNode bindings = ports.get(containerPort);
            if (bindings == null || !bindings.isArray() || bindings.size() == 0) {
                parts.add(containerPort);
                continue;
            }
            for (JsonNode b : bindings) {
                parts.add(fallback(text(b, "HostIp"), "0.0.0.0") + ":" + text(b, "HostPort")
                        + " → " + containerPort);
            }
        }
        return String.join(", ", parts);
    }

    /** 格式化容器网络与 IP。 */
    private static String inspectNetworks(JsonNode networks) {
        if (networks == null || !networks.isObject() || networks.size() == 0) {
            return "";
        }
        List<String> names = new ArrayList<>();
        networks.fieldNames().forEachRemaining(names::add);
        names.sort(String::compareTo);
        List<String> parts = new ArrayList<>();
        for (String name : names) {
            JsonNode n = networks.get(name);
            parts.add(name + "(" + fallback(text(n, "IPAddress"), "无 IP") + ")");
        }
        return String.join(", ", parts);
    }

    /** 格式化列表中的端口映射。 */
    private static String formatPorts(JsonNode ports) {
        if (ports == null || !ports.isArray()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode p : ports) {
            int privatePort = intVal(p, "PrivatePort");
            int publicPort = intVal(p, "PublicPort");
            String type = text(p, "Type");
            if (publicPort > 0) {
                parts.add(fallback(text(p, "IP"), "0.0.0.0") + ":" + publicPort
                        + " → " + privatePort + "/" + type);
            } else {
                parts.add(privatePort + "/" + type);
            }
        }
        return String.join(", ", parts);
    }

    /** 格式化镜像标签（无标签返回 <none>:<none>）。 */
    private static String imageTag(JsonNode tags) {
        List<String> out = new ArrayList<>();
        if (tags != null && tags.isArray()) {
            for (JsonNode t : tags) {
                String s = t.asText("");
                if (!s.trim().isEmpty()) {
                    out.add(s);
                }
            }
        }
        if (out.isEmpty()) {
            return "<none>:<none>";
        }
        out.sort(String::compareTo);
        return String.join(", ", out);
    }

    /** 截取 ID 前 12 位。 */
    private static String shortID(String id) {
        if (id == null) {
            return "";
        }
        return id.length() > 12 ? id.substring(0, 12) : id;
    }

    /** 格式化 Unix 秒时间戳（非正值返回 —）。 */
    private static String formatUnixSeconds(long sec) {
        if (sec <= 0) {
            return "—";
        }
        return TIME_FMT.format(Instant.ofEpochSecond(sec));
    }

    /** 将字节数格式化为可读单位。 */
    private static String humanBytes(long n) {
        if (n < 1024) {
            return n + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double v = n;
        for (String u : units) {
            v /= 1024;
            if (v < 1024) {
                return String.format(Locale.ROOT, "%.2f %s", v, u);
            }
        }
        return String.format(Locale.ROOT, "%.2f PiB", v / 1024);
    }

    /** 布尔转「是/否」。 */
    private static String boolText(boolean b) {
        return b ? "是" : "否";
    }

    /** 空值回退到默认值。 */
    private static String fallback(String v, String def) {
        return v == null || v.trim().isEmpty() ? def : v;
    }

    /** 按码点截断字符串并追加省略号。 */
    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        int[] cps = s.codePoints().toArray();
        if (cps.length <= max) {
            return s;
        }
        return new String(cps, 0, max) + "…";
    }

    /** 读取 JSON 字段文本（缺失或 null 返回空串）。 */
    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    /** 读取 JSON 字段整数值（缺失或 null 返回 0）。 */
    private static int intVal(JsonNode node, String field) {
        if (node == null) {
            return 0;
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? 0 : v.asInt(0);
    }

    /** 读取 JSON 字段长整数值（缺失或 null 返回 0）。 */
    private static long longVal(JsonNode node, String field) {
        if (node == null) {
            return 0;
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? 0 : v.asLong(0);
    }

    /** 将 JSON 字符串数组追加到列表。 */
    private static void appendTexts(List<String> out, JsonNode arr) {
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                out.add(n.asText(""));
            }
        }
    }
}
