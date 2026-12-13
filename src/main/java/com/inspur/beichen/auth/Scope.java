package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class Scope {

    public static final String GLOBAL = "global";
    public static final String RESTRICTED = "restricted";
    public static final String ASSET_ALL = "all";
    public static final String ASSET_LIMITED = "limited";

    public String mode = GLOBAL;
    public List<String> groups = new ArrayList<>();
    public String assetMode;
    public List<AssetScope> assetLabels = new ArrayList<>();

    public static Scope global() {
        return new Scope();
    }

    public static Scope restricted(List<String> groups) {
        Scope s = new Scope();
        s.mode = RESTRICTED;
        s.groups = groups == null ? new ArrayList<>() : new ArrayList<>(groups);
        return s;
    }

    public boolean isGlobal() {
        return GLOBAL.equals(mode);
    }

    public boolean containsGroup(String group) {
        if (isGlobal()) {
            return true;
        }
        return group != null && groups.contains(group);
    }

    public String normalizedAssetMode() {
        return assetMode == null || assetMode.isBlank() ? ASSET_ALL : assetMode;
    }

    public boolean limitsAssets() {
        return ASSET_LIMITED.equals(normalizedAssetMode());
    }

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

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class AssetScope {
        public String key;
        public String value;

        public AssetScope() {
        }

        public AssetScope(String key, String value) {
            this.key = key;
            this.value = value;
        }
    }
}
