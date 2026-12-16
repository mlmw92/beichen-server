package com.inspur.beichen.asset;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 资产（配置项）记录：主机或中间件实例及其属性、标签、忽略标记与最近上报时间。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Asset {
    /** 资产 ID。 */
    public long id;
    /** 类型 key（host / middleware-instance 等）。 */
    public String typeKey;
    /** 自然键（主机名，或 <类型>:<地址>）。 */
    public String naturalKey;
    /** 显示名。 */
    public String name;
    /** 所属节点主机名。 */
    public String node;
    /** 创建时间。 */
    public long createdAt;
    /** 更新时间。 */
    public long updatedAt;
    /** 资产属性生效值（人工优先，其次采集值）。 */
    public Map<String, String> attrs = new LinkedHashMap<>();
    /** 是否已被忽略（隐藏）。 */
    public boolean ignored;
    /** 忽略原因。 */
    public String ignoreReason;
    /** 忽略操作者。 */
    public String ignoredBy;
    /** 忽略时间（毫秒）。 */
    public long ignoredAt;
    /** 最近一次采集发现时间。 */
    public Long lastSeenAt;
    /** 管理标签（分类维度，与属性分开）。 */
    public Map<String, String> labels = new LinkedHashMap<>();
    /** 属性逐来源明细（同一 key 可同时有 discovery 与 manual）。 */
    @JsonIgnore
    public List<AttrDetail> attrDetails = new ArrayList<>();

    /** 一条属性的来源明细。 */
    public static class AttrDetail {
        /** 属性键。 */
        public String key;
        /** 属性值。 */
        public String value;
        /** 来源：discovery / manual。 */
        public String source;
        /** 更新时间。 */
        public long updatedAt;
        /** 更新人。 */
        public String updatedBy;
    }

    /** 人工维护的责任人（owner 属性的 manual 值），未指派返回空串。 */
    public String owner() {
        for (AttrDetail d : attrDetails) {
            if ("owner".equals(d.key) && "manual".equals(d.source)) {
                return d.value == null ? "" : d.value.trim();
            }
        }
        return "";
    }

    /** 是否存在采集来源的属性值（纯人工建档资产为 false）。 */
    public boolean hasDiscovery() {
        for (AttrDetail d : attrDetails) {
            if ("discovery".equals(d.source)) {
                return true;
            }
        }
        return false;
    }

    /** 人工值条数。 */
    public int manualCount() {
        int n = 0;
        for (AttrDetail d : attrDetails) {
            if ("manual".equals(d.source)) {
                n++;
            }
        }
        return n;
    }

    /** 同时存在人工与采集来源的字段数量。 */
    public int conflictCount() {
        return conflictKeys().size();
    }

    /** 同时存在人工与采集来源的字段名（字典序）。 */
    public List<String> conflictKeys() {
        Map<String, boolean[]> byKey = new LinkedHashMap<>();
        for (AttrDetail d : attrDetails) {
            boolean[] flags = byKey.computeIfAbsent(d.key, k -> new boolean[2]);
            if ("manual".equals(d.source)) {
                flags[0] = true;
            } else if ("discovery".equals(d.source)) {
                flags[1] = true;
            }
        }
        TreeSet<String> keys = new TreeSet<>();
        for (Map.Entry<String, boolean[]> e : byKey.entrySet()) {
            if (e.getValue()[0] && e.getValue()[1]) {
                keys.add(e.getKey());
            }
        }
        return new ArrayList<>(keys);
    }

    /** 派生状态：无采集值 archived；最近上报早于阈值 missing；否则 online。 */
    public String status(long staleBefore) {
        if (!hasDiscovery()) {
            return "archived";
        }
        long seen = lastSeenAt == null ? 0L : lastSeenAt;
        return seen < staleBefore ? "missing" : "online";
    }

    /** 派生来源：无人工值 auto；存在同字段冲突 mixed；其余 manual。 */
    public String sourceKind() {
        if (manualCount() == 0) {
            return "auto";
        }
        return conflictCount() > 0 ? "mixed" : "manual";
    }

    /** 展示用资产 ID（ast_<id>）。 */
    public String displayId() {
        return "ast_" + id;
    }

    /** 容器类资产（pod / workload）身份；非容器类型或自然键不合法返回 null。 */
    public ContainerIdentity container() {
        if (!"pod".equals(typeKey) && !"workload".equals(typeKey)) {
            return null;
        }
        String key = naturalKey == null ? "" : naturalKey.trim();
        String[] parts = key.split("/");
        if (parts.length < 4) {
            return null;
        }
        String cluster = String.join("/", java.util.Arrays.copyOf(parts, parts.length - 3));
        String namespace = parts[parts.length - 3];
        String kind = parts[parts.length - 2];
        String name = parts[parts.length - 1];
        if (cluster.isEmpty() || namespace.isEmpty() || kind.isEmpty() || name.isEmpty()) {
            return null;
        }
        return new ContainerIdentity(cluster, namespace, kind, name);
    }

    /** 容器类资产身份三元组（对 pod 而言 kind 恒为 pod）。 */
    public record ContainerIdentity(String cluster, String namespace, String kind, String name) {
    }
}
