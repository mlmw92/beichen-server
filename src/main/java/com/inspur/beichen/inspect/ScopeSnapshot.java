package com.inspur.beichen.inspect;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一次巡检的范围快照（节点维度 + 业务标签维度）。
 *
 * <p>两个维度各自带显式的模式标志，不靠「清单空不空」猜：空清单 + limited = 该维度不允许
 * 任何资产（fail-closed），空清单 + all = 该维度不生效。少了这个标志，一次序列化往返就会把
 * 「受限且为空」变成「不限」。</p>
 */
public class ScopeSnapshot {

    public static final String MODE_ALL = "all";
    public static final String MODE_LIMITED = "limited";

    public String nodeMode = MODE_ALL;
    /** null 表示该维度不限；非 null（可能是空列表）表示受限。 */
    public List<String> nodes;
    public String assetMode = MODE_ALL;
    public List<ScopeLabel> labels;

    public static ScopeSnapshot all() {
        ScopeSnapshot s = new ScopeSnapshot();
        s.normalize();
        return s;
    }

    public static ScopeSnapshot limitedNodes(List<String> nodes) {
        ScopeSnapshot s = new ScopeSnapshot();
        s.nodeMode = MODE_LIMITED;
        s.nodes = nodes == null ? new ArrayList<>() : new ArrayList<>(nodes);
        s.normalize();
        return s;
    }

    public static ScopeSnapshot limitedLabels(List<ScopeLabel> labels) {
        ScopeSnapshot s = new ScopeSnapshot();
        s.assetMode = MODE_LIMITED;
        s.labels = labels == null ? new ArrayList<>() : new ArrayList<>(labels);
        s.normalize();
        return s;
    }

    /** 缺省即受限（与鉴权范围同取向），未知取值同样按受限：方向永远朝 fail-closed。 */
    static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "";
        }
        return MODE_ALL.equalsIgnoreCase(mode.trim()) ? MODE_ALL : MODE_LIMITED;
    }

    public void normalize() {
        nodeMode = normalizeMode(nodeMode);
        if (nodeMode.isEmpty()) {
            nodeMode = MODE_LIMITED;
        }
        if (MODE_ALL.equals(nodeMode)) {
            nodes = null;
        } else {
            nodes = dedup(nodes);
        }
        assetMode = normalizeMode(assetMode);
        if (assetMode.isEmpty()) {
            assetMode = MODE_LIMITED;
        }
        if (MODE_ALL.equals(assetMode)) {
            labels = null;
        } else {
            labels = dedupLabels(labels);
        }
    }

    /**
     * 两个快照的交集：任一维度受限即为受限，取值取两个清单的交集。
     * 交集只朝收窄方向变——保存者被降权后，定时任务不会继续拿着旧的更宽范围跑。
     */
    public ScopeSnapshot intersect(ScopeSnapshot other) {
        ScopeSnapshot a = copy(this);
        ScopeSnapshot b = copy(other);
        ScopeSnapshot out = new ScopeSnapshot();
        if (MODE_LIMITED.equals(a.nodeMode) || MODE_LIMITED.equals(b.nodeMode)) {
            out.nodeMode = MODE_LIMITED;
            out.nodes = intersectStrings(
                    MODE_LIMITED.equals(a.nodeMode) ? a.nodes : null,
                    MODE_LIMITED.equals(b.nodeMode) ? b.nodes : null);
        } else {
            out.nodeMode = MODE_ALL;
            out.nodes = null;
        }
        if (MODE_LIMITED.equals(a.assetMode) || MODE_LIMITED.equals(b.assetMode)) {
            out.assetMode = MODE_LIMITED;
            out.labels = intersectLabels(
                    MODE_LIMITED.equals(a.assetMode) ? a.labels : null,
                    MODE_LIMITED.equals(b.assetMode) ? b.labels : null);
        } else {
            out.assetMode = MODE_ALL;
            out.labels = null;
        }
        out.normalize();
        return out;
    }

    /** 任一维度受限且清单为空即恒空：调用方应拒绝执行，而不是产出「0 资产 0 差异」的记录。 */
    @JsonIgnore
    public boolean isEmpty() {
        if (MODE_LIMITED.equals(nodeMode) && (nodes == null || nodes.isEmpty())) {
            return true;
        }
        return MODE_LIMITED.equals(assetMode) && (labels == null || labels.isEmpty());
    }

    private static ScopeSnapshot copy(ScopeSnapshot s) {
        ScopeSnapshot out = new ScopeSnapshot();
        if (s != null) {
            out.nodeMode = s.nodeMode;
            out.nodes = s.nodes == null ? null : new ArrayList<>(s.nodes);
            out.assetMode = s.assetMode;
            out.labels = s.labels == null ? null : new ArrayList<>(s.labels);
        }
        out.normalize();
        return out;
    }

    private static List<String> dedup(List<String> in) {
        Set<String> seen = new LinkedHashSet<>();
        if (in != null) {
            for (String v : in) {
                if (v != null && !v.isBlank()) {
                    seen.add(v.trim());
                }
            }
        }
        return new ArrayList<>(seen);
    }

    private static List<ScopeLabel> dedupLabels(List<ScopeLabel> in) {
        Set<String> seen = new LinkedHashSet<>();
        List<ScopeLabel> out = new ArrayList<>();
        if (in != null) {
            for (ScopeLabel l : in) {
                if (l == null || l.key() == null || l.key().isBlank()
                        || l.value() == null || l.value().isBlank()) {
                    continue;
                }
                String key = l.key().trim();
                String value = l.value().trim();
                if (seen.add(key + "=" + value)) {
                    out.add(new ScopeLabel(key, value));
                }
            }
        }
        out.sort((x, y) -> x.key().equals(y.key())
                ? x.value().compareTo(y.value()) : x.key().compareTo(y.key()));
        return out;
    }

    private static List<String> intersectStrings(List<String> a, List<String> b) {
        if (a == null) {
            return new ArrayList<>(b == null ? List.of() : b);
        }
        if (b == null) {
            return new ArrayList<>(a);
        }
        List<String> out = new ArrayList<>();
        for (String v : a) {
            if (b.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    private static List<ScopeLabel> intersectLabels(List<ScopeLabel> a, List<ScopeLabel> b) {
        if (a == null) {
            return new ArrayList<>(b == null ? List.of() : b);
        }
        if (b == null) {
            return new ArrayList<>(a);
        }
        List<ScopeLabel> out = new ArrayList<>();
        for (ScopeLabel l : a) {
            if (b.stream().anyMatch(x -> Objects.equals(x.key(), l.key())
                    && Objects.equals(x.value(), l.value()))) {
                out.add(l);
            }
        }
        return out;
    }
}
