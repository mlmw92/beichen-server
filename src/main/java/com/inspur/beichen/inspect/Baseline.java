package com.inspur.beichen.inspect;

/**
 * 某资产类型的期望值来源：标杆资产在设定时刻的配置快照。
 *
 * <p>期望值的语义是「同类资产该长什么样」，所以标杆快照与巡检使用同一套关注字段口径，
 * 不会把 up 这类运行态字段带进去。</p>
 */
public record Baseline(String typeKey, long assetId, String assetKey, long snapshotId,
                       String setBy, long setAt) {
}
