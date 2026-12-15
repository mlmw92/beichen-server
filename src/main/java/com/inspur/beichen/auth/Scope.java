package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

/** 数据范围：节点分组可见范围与资产标签可见范围。 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class Scope {

    /** 全局范围：可见所有节点分组。 */
    public static final String GLOBAL = "global";
    /** 受限范围：仅可见 groups 中的分组。 */
    public static final String RESTRICTED = "restricted";
    /** 资产范围：不限制。 */
    public static final String ASSET_ALL = "all";
    /** 资产范围：按 assetLabels 限制。 */
    public static final String ASSET_LIMITED = "limited";

    /** 节点分组范围模式。 */
    public String mode = GLOBAL;
    /** 受限模式下的分组列表。 */
    public List<String> groups = new ArrayList<>();
    /** 资产范围模式。 */
    public String assetMode;
    /** 资产范围标签选择器列表。 */
    public List<AssetScope> assetLabels = new ArrayList<>();

    /** 创建全局范围。 */
    public static Scope global() {
        return new Scope();
    }

    /** 创建限定分组的受限范围。 */
    public static Scope restricted(List<String> groups) {
        Scope s = new Scope();
        s.mode = RESTRICTED;
        s.groups = groups == null ? new ArrayList<>() : new ArrayList<>(groups);
        return s;
    }

    /** 是否为全局范围。 */
    public boolean isGlobal() {
        return GLOBAL.equals(mode);
    }

    /** 判断是否可访问指定分组：全局范围始终允许，受限范围需分组在列表中。 */
    public boolean containsGroup(String group) {
        if (isGlobal()) {
            return true;
        }
        return group != null && groups.contains(group);
    }

    /** 返回规范化后的资产范围模式（未配置时视为 all）。 */
    public String normalizedAssetMode() {
        return assetMode == null || assetMode.isBlank() ? ASSET_ALL : assetMode;
    }

    /** 是否按资产标签限制可见资产。 */
    public boolean limitsAssets() {
        return ASSET_LIMITED.equals(normalizedAssetMode());
    }

    /** 返回过滤掉空 key/value 后的有效资产标签选择器。 */
    public List<AssetScope> effectiveAssetSelectors() {
        List<AssetScope> out = new ArrayList<>();
        if (assetLabels == null) {
            return out;
        }
        for (AssetScope s : assetLabels) {
            if (s != null && s.key != null && !s.key.isBlank() && s.value != null && !s.value.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }

    /** 资产范围标签选择器（标签键 = 标签值）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class AssetScope {
        /** 标签键。 */
        public String key;
        /** 标签值。 */
        public String value;

        /** JSON 反序列化用无参构造器。 */
        public AssetScope() {
        }

        /** 构造指定标签键值的选择器。 */
        public AssetScope(String key, String value) {
            this.key = key;
            this.value = value;
        }
    }
}
