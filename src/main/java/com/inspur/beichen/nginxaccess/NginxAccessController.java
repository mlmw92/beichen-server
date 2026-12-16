package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.screen.ScreenConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Nginx 访问分析接口：大屏「Nginx 分析」板块的访问量汇总与请求来源地理分布。
 * 权限点统一为 {@code middleware:read}；实例列表按身份节点分组范围过滤，
 * 全局窗口统计与 Go 版保持一致不携带节点维度。
 */
@RestController
public class NginxAccessController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(NginxAccessController.class);

    /** Nginx 访问日志聚合窗口。 */
    private final NginxAccessWindow window;
    /** 时序库查询客户端。 */
    private final VmQueryClient vm;
    /** 节点注册表（补全实例所属节点 IP/分组范围过滤）。 */
    private final NodeRegistry nodes;
    /** 数据大屏配置（读取部署地覆盖）。 */
    private final ScreenConfigStore screen;
    /** 自动探测到的服务器所在地。 */
    private final Supplier<String> serverProvince;

    /** Spring 装配构造：注入探测器并提供所在地供应商。 */
    @Autowired
    public NginxAccessController(NginxAccessWindow window, VmQueryClient vm, NodeRegistry nodes,
                                 ScreenConfigStore screen, ServerLocationDetector detector) {
        this(window, vm, nodes, screen, detector::province);
    }

    /** 指定所在地供应商的构造器（便于测试）。 */
    public NginxAccessController(NginxAccessWindow window, VmQueryClient vm, NodeRegistry nodes,
                                 ScreenConfigStore screen, Supplier<String> serverProvince) {
        this.window = window;
        this.vm = vm;
        this.nodes = nodes;
        this.screen = screen;
        this.serverProvince = serverProvince == null ? () -> ServerLocationDetector.DEFAULT_PROVINCE : serverProvince;
    }

    /** 大屏 Nginx 分析板块的实例级访问汇总。 */
    public static class NginxAccessInstance {
        /** 实例地址。 */
        public String instance;
        /** 所属节点。 */
        public String node;
        /** 节点 IP。 */
        public String nodeIp;
        /** 实例别名。 */
        public String name;
        /** 是否存活。 */
        public boolean up;
        /** 活跃连接数。 */
        public double activeConnections;
        /** 窗口内请求数。 */
        public double requests;
        /** 窗口内响应字节数。 */
        public double bytes;
        /** 窗口内每秒请求数。 */
        public double reqRate;
    }

    /** 地图动线起终点对（中文名 + 英文名，坐标由前端按地图 name 解析）。 */
    public static class NginxAccessLine {
        /** 来源地中文名。 */
        public String from;
        /** 来源地英文名。 */
        public String fromEn;
        /** 部署地中文名。 */
        public String to;
        /** 部署地英文名。 */
        public String toEn;
        /** 请求量。 */
        public double value;
    }

    /** 返回 Nginx 访问量统计（窗口内汇总 + 实例级状态）。 */
    @GetMapping("/api/v1/middleware/nginx/access/summary")
    @RequirePermission("middleware:read")
    public Map<String, Object> summary(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        NginxAccessWindow.Summary s = window == null ? new NginxAccessWindow.Summary() : window.summary();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("totalRequests", s.totalRequests);
        body.put("totalRate", s.totalRate);
        body.put("totalBytes", s.totalBytes);
        body.put("statusCounts", s.statusCounts);
        body.put("topUris", s.topUris);
        body.put("topIps", s.topIps);
        body.put("instanceSummaries", s.instanceSummaries);

        // 实例级 up/连接数（复用 nginx_instance_up + nginx_active_connections）
        Map<String, NginxAccessInstance> instances = new LinkedHashMap<>();
        for (Series series : safeInstant("nginx_instance_up")) {
            Map<String, String> labels = series.labels() == null ? Map.of() : series.labels();
            String node = labels.get("node");
            String instance = labels.get("instance");
            if (node == null || node.isBlank() || instance == null || instance.isBlank()
                    || series.points() == null || series.points().isEmpty()) {
                continue;
            }
            String key = node + "|" + instance;
            if (!instances.containsKey(key)) {
                NginxAccessInstance item = new NginxAccessInstance();
                item.instance = instance;
                item.node = node;
                String nodeIp = labels.get("node_ip");
                if (nodeIp == null || nodeIp.isBlank()) {
                    Node nd = nodes.get(node).orElse(null);
                    nodeIp = nd == null || nd.ip == null ? "" : nd.ip;
                }
                item.nodeIp = nodeIp;
                String name = labels.get("name");
                item.name = name == null ? "" : name;
                List<Point> points = series.points();
                item.up = points.get(points.size() - 1).value() > 0;
                instances.put(key, item);
            }
        }
        for (Series series : safeInstant("nginx_active_connections")) {
            Map<String, String> labels = series.labels() == null ? Map.of() : series.labels();
            String key = labels.get("node") + "|" + labels.get("instance");
            NginxAccessInstance item = instances.get(key);
            if (item != null && series.points() != null && !series.points().isEmpty()) {
                List<Point> points = series.points();
                item.activeConnections = round2(points.get(points.size() - 1).value());
            }
        }
        // 合并窗口内实例速率（key 与窗口实例键一致）
        for (Map.Entry<String, NginxAccessWindow.InstanceRate> e : s.instances.entrySet()) {
            NginxAccessInstance item = instances.get(e.getKey());
            if (item != null) {
                item.requests = e.getValue().requests;
                item.bytes = e.getValue().bytes;
                item.reqRate = e.getValue().rate;
            }
        }
        // 资源范围：受限用户只能看到范围内节点上的实例
        List<NginxAccessInstance> visible = new ArrayList<>();
        for (Map.Entry<String, NginxAccessInstance> e : instances.entrySet()) {
            if (canSeeNode(principal, e.getValue().node)) {
                visible.add(e.getValue());
            }
        }
        body.put("instances", visible);
        return body;
    }

    /** 返回请求来源地理分布（热力点 + 部署点 + 动线）。scope=cn 中国省份地图；scope=world 世界国家地图。 */
    @GetMapping("/api/v1/middleware/nginx/access/geo")
    @RequirePermission("middleware:read")
    public Map<String, Object> geo(@RequestParam(value = "scope", required = false) String scope,
                                   @RequestParam(value = "instance", required = false) String instance,
                                   @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                   AuthPrincipal principal) {
        String normalizedScope = "world".equals(scope) ? "world" : "cn";
        List<NginxAccessWindow.Point> points = window == null
                ? new ArrayList<>() : window.pointsFor(normalizedScope, instance == null ? "" : instance);

        // 部署点：默认取自动探测到的省级行政区；若大屏配置显式指定所在地则以配置为准。
        String deployName = screen == null ? "" : screen.get().deployLocation;
        if (!ScreenConfigStore.isValidDeployLocation(deployName)) {
            String detected = serverProvince.get();
            deployName = ScreenConfigStore.isValidDeployLocation(detected)
                    ? detected : ServerLocationDetector.DEFAULT_PROVINCE;
        }
        NginxAccessWindow.Point center = new NginxAccessWindow.Point();
        if ("world".equals(normalizedScope)) {
            deployName = "中国";
            center.name = deployName;
            center.countryEn = "China";
        } else {
            center.name = deployName;
            center.countryEn = "";
        }
        for (NginxAccessWindow.Point p : points) {
            if (p.name != null && p.name.equals(deployName)) {
                center.requests += p.requests;
                center.bytes += p.bytes;
            }
        }
        // 动线：各来源点 → 部署点
        List<NginxAccessLine> lines = new ArrayList<>();
        for (NginxAccessWindow.Point p : points) {
            if (p.name != null && p.name.equals(deployName)) {
                continue;
            }
            NginxAccessLine line = new NginxAccessLine();
            line.from = p.name;
            line.fromEn = p.countryEn;
            line.to = deployName;
            line.toEn = center.countryEn;
            line.value = p.requests;
            lines.add(line);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", normalizedScope);
        body.put("points", points);
        body.put("deployPoints", List.of(center));
        body.put("lines", lines);
        return body;
    }

    /** 查询指标最新值；查询失败时记告警并降级为空列表，避免单个指标拖垮大屏。 */
    private List<Series> safeInstant(String metric) {
        try {
            List<Series> out = vm.queryInstant(null, metric, Map.of());
            return out == null ? List.of() : out;
        } catch (RuntimeException e) {
            LOG.warn("查询 Nginx 访问分析指标失败: metric={}, err={}", metric, e.getMessage());
            return List.of();
        }
    }

    /** 判断当前身份是否可见指定节点上的实例（未启用认证/全局范围可见全部）。 */
    private boolean canSeeNode(AuthPrincipal p, String node) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        Node nd = nodes.get(node).orElse(null);
        return nd != null && nd.group != null && !nd.group.isBlank() && p.canAccessGroup(nd.group);
    }

    /** 保留两位小数。 */
    private static double round2(double v) {
        return Math.floor(v * 100 + 0.5) / 100.0;
    }
}
