package com.inspur.beichen.inspect;

/**
 * 一条巡检差异项。
 *
 * <p>资产身份（type / key / name / node）冗余在这里：资产被删除后，历史结论仍应可读。</p>
 */
public record InspectFinding(long id, long runId, long assetId, String assetType,
                             String assetKey, String assetName, String node,
                             String field, String kind, String level,
                             String expected, String actual, long at,
                             long baselineAssetId) {

    static final String KIND_ADDED = "added";
    static final String KIND_CHANGED = "changed";
    static final String KIND_MISSING = "missing";
    static final String KIND_DEVIATION = "deviation";

    static final String LEVEL_INFO = "info";
    static final String LEVEL_WARNING = "warning";
    static final String LEVEL_CRITICAL = "critical";

    static InspectFinding of(long assetId, String assetType, String assetKey, String assetName,
                             String node, long at, String field, String kind, String level,
                             String expected, String actual, long baselineAssetId) {
        return new InspectFinding(0, 0, assetId, assetType, assetKey, assetName, node,
                field, kind, level, expected, actual, at, baselineAssetId);
    }
}
