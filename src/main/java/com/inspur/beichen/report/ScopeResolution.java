package com.inspur.beichen.report;

import com.inspur.beichen.inspect.ScopeSnapshot;

import java.util.Map;

/**
 * 身份折算后的报告范围与「无权限跳过」章节。
 *
 * @param scope   生效的资源范围快照
 * @param skipped 因缺少权限而跳过的章节（章节 ID -> 原因）
 */
public record ScopeResolution(ScopeSnapshot scope, Map<String, String> skipped) {

    /** 不限范围且不跳过任何章节的解析结果。 */
    public static ScopeResolution all() {
        return new ScopeResolution(ScopeSnapshot.all(), Map.of());
    }
}
