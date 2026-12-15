package com.inspur.beichen.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 单条指标元数据。可选字段用 null 表示，序列化时省略（与 Go 版 omitempty 一致）；
 * unit 为空串时保留，因为 Go 的 unit 字段没有 omitempty。
 */
/**
 * 单条指标元数据。
 *
 * @param name      时序库中的指标名
 * @param title     中文展示名
 * @param category  所属分类 key
 * @param unit      单位（可为空串）
 * @param chart     建议图表类型（line/area/bar/gauge）
 * @param desc      指标说明，可为 null
 * @param worseWhen 恶化方向（high/low），可为 null
 * @param noAlert   是否不适合配置告警阈值，可为 null
 * @param dynamic   指标名是否动态生成（如按日志模式或操作类型），可为 null
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricMeta(String name, String title, String category, String unit, String chart,
                         String desc, String worseWhen, Boolean noAlert, Boolean dynamic) {
}
