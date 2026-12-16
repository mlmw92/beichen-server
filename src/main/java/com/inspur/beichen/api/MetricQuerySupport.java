package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.util.MultiValueMap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 指标查询与导出的公共支撑：指标名校验、查询参数解析（node / labels / labels.* / instance）、
 * 节点范围判定与受限身份的序列可见性过滤。
 */
final class MetricQuerySupport {

    /** 允许的指标名格式（Prometheus 指标名规则，长度不超过 200）。 */
    static final Pattern METRIC_NAME = Pattern.compile("^[a-zA-Z_:][a-zA-Z0-9_:]{0,199}$");

    private MetricQuerySupport() {
    }

    /**
     * 解析后的查询目标。
     *
     * @param node   生效的节点目标（空串表示跨节点查询）
     * @param labels 传给时序库的等值标签（不含 node，避免重复匹配）
     */
    record Target(String node, Map<String, String> labels) {
    }

    /**
     * 参数解析结果：成功时 target 非空；失败时 error 为面向用户的错误文案。
     *
     * @param target 查询目标
     * @param error  错误文案
     */
    record Result(Target target, String error) {
        /** 是否解析成功。 */
        boolean ok() {
            return error == null;
        }
    }

    /** 构造失败结果。 */
    private static Result fail(String message) {
        return new Result(null, message);
    }

    /**
     * 解析 node、labels.node、labels.*、labels（逗号分隔 key=value）与 instance。
     * 多个节点来源冲突或 labels.node 为空时返回错误，调用方据此返回 400 且不得查询时序库。
     */
    static Result parseTarget(MultiValueMap<String, String> q) {
        // 1. node 参数：重复出现且值不一致视为冲突
        String node = "";
        List<String> nodeValues = q.get("node");
        if (nodeValues != null && !nodeValues.isEmpty()) {
            node = trim(nodeValues.get(0));
            for (int i = 1; i < nodeValues.size(); i++) {
                if (!trim(nodeValues.get(i)).equals(node)) {
                    return fail("节点参数冲突");
                }
            }
        }

        // 2. labels.node 参数：重复出现且值不一致同样视为冲突
        String labelNode = null;
        List<String> labelNodeValues = q.get("labels.node");
        if (labelNodeValues != null && !labelNodeValues.isEmpty()) {
            labelNode = trim(labelNodeValues.get(0));
            for (int i = 1; i < labelNodeValues.size(); i++) {
                if (!trim(labelNodeValues.get(i)).equals(labelNode)) {
                    return fail("节点参数冲突");
                }
            }
        }

        Map<String, String> labels = new LinkedHashMap<>();
        // 3. instance 查询参数（面板与导出的显式实例过滤）
        String instance = first(q, "instance");
        if (!instance.isEmpty()) {
            labels.put("instance", instance);
        }

        // 4. labels.<key>=<value> 形式（指标浏览与导出使用）
        for (Map.Entry<String, List<String>> e : q.entrySet()) {
            String key = e.getKey();
            if (!key.startsWith("labels.") || "labels.node".equals(key)) {
                continue;
            }
            String name = key.substring("labels.".length());
            if (name.isEmpty() || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            labels.put(name, e.getValue().get(0));
        }

        // 5. labels=k=v,... 形式（面板导出使用；可重复出现）
        List<String> labelParams = q.get("labels");
        if (labelParams != null) {
            for (String raw : labelParams) {
                if (raw == null) {
                    continue;
                }
                for (String part : raw.split(",")) {
                    String kv = part.trim();
                    if (kv.isEmpty()) {
                        continue;
                    }
                    int idx = kv.indexOf('=');
                    if (idx < 0) {
                        continue;
                    }
                    String k = kv.substring(0, idx).trim();
                    String v = kv.substring(idx + 1).trim();
                    if ("node".equals(k)) {
                        if (v.isEmpty()) {
                            return fail("节点参数冲突");
                        }
                        if (labelNode == null) {
                            labelNode = v;
                        } else if (!labelNode.equals(v)) {
                            return fail("节点参数冲突");
                        }
                    } else if (!k.isEmpty()) {
                        labels.put(k, v);
                    }
                }
            }
        }

        // 6. 合并 labels.node 与 node，冲突或空值直接拒绝
        if (labelNode != null) {
            if (labelNode.isEmpty() || (!node.isEmpty() && !node.equals(labelNode))) {
                return fail("节点参数冲突");
            }
            if (node.isEmpty()) {
                node = labelNode;
            }
        }
        labels.remove("node");
        return new Result(new Target(node, labels), null);
    }

    /** 判断显式节点目标是否在主体范围内；受限身份要求节点已注册且分组可见（fail-closed）。 */
    static boolean nodeInScope(AuthPrincipal p, NodeRegistry nodes, String node) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        if (node == null || node.isEmpty()) {
            return true;
        }
        Node n = nodes.get(node).orElse(null);
        return n != null && n.group != null && !n.group.isEmpty() && p.canAccessGroup(n.group);
    }

    /** 判断受限身份是否存在至少一个分组内可见的主机节点。 */
    static boolean hasVisibleNode(AuthPrincipal p, NodeRegistry nodes) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        for (Node n : nodes.listHostNodes()) {
            if (n.group != null && !n.group.isEmpty() && p.canAccessGroup(n.group)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 过滤时序库返回的序列：受限身份只保留带 node 标签、属于可见分组节点，
     * 且与显式节点目标一致的序列；未归属或未注册节点的序列一律剔除。
     */
    static List<Series> visibleSeries(AuthPrincipal p, NodeRegistry nodes, String node, List<Series> series) {
        if (series == null) {
            return List.of();
        }
        if (p == null || p.isGlobal()) {
            return series;
        }
        List<Series> out = new ArrayList<>(series.size());
        for (Series s : series) {
            Map<String, String> labels = s.labels();
            String name = labels == null ? null : labels.get("node");
            if (name == null || name.isEmpty()) {
                continue;
            }
            if (node != null && !node.isEmpty() && !node.equals(name)) {
                continue;
            }
            Node n = nodes.get(name).orElse(null);
            if (n == null || n.group == null || n.group.isEmpty() || !p.canAccessGroup(n.group)) {
                continue;
            }
            out.add(s);
        }
        return out;
    }

    /** 取查询参数的首个值并去除首尾空白；缺失返回空串。 */
    static String first(MultiValueMap<String, String> q, String name) {
        String value = q.getFirst(name);
        return value == null ? "" : value.trim();
    }

    /** 字符串去空白，null 视为空串。 */
    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
