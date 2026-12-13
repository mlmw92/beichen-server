package com.inspur.beichen.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 单条指标元数据。可选字段用 null 表示，序列化时省略（与 Go 版 omitempty 一致）；
 * unit 为空串时保留，因为 Go 的 unit 字段没有 omitempty。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricMeta(String name, String title, String category, String unit, String chart,
                         String desc, String worseWhen, Boolean noAlert, Boolean dynamic) {
}
