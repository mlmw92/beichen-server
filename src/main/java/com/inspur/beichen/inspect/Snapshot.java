package com.inspur.beichen.inspect;

import java.util.Map;

/** 资产配置快照头；{@code fields} 只在读取最近一次快照时填充。 */
public record Snapshot(long id, long assetId, long takenAt, Map<String, String> fields) {
}
