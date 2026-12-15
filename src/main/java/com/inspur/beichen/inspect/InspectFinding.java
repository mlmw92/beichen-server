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

    /** 差异类型：相对基线新增。 */
    static final String KIND_ADDED = "added";
    /** 差异类型：字段值变更。 */
    static final String KIND_CHANGED = "changed";
    /** 差异类型：相对基线缺失。 */
    static final String KIND_MISSING = "missing";
    /** 差异类型：偏离期望值。 */
    static final String KIND_DEVIATION = "deviation";

    /** 级别：提示。 */
    static final String LEVEL_INFO = "info";
    /** 级别：警告。 */
    static final String LEVEL_WARNING = "warning";
    /** 级别：严重。 */
    static final String LEVEL_CRITICAL = "critical";

    /** 构造未持久化（id/runId 为 0）的差异项。 */
    static InspectFinding of(long assetId, String assetType, String assetKey, String assetName,
                             String node, long at, String field, String kind, String level,
                             String expected, String actual, long baselineAssetId) {
        return new InspectFinding(0, 0, assetId, assetType, assetKey, assetName, node,
                field, kind, level, expected, actual, at, baselineAssetId);
    }
}
