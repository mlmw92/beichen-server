package com.inspur.beichen.report;

import com.inspur.beichen.inspect.ScopeSnapshot;

import java.util.Map;

/** 身份折算后的报告范围与「无权限跳过」章节。 */
public record ScopeResolution(ScopeSnapshot scope, Map<String, String> skipped) {

    public static ScopeResolution all() {
        return new ScopeResolution(ScopeSnapshot.all(), Map.of());
    }
}
