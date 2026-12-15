package com.inspur.beichen.metrics;

import java.util.List;
import java.util.Map;

/**
 * 时序序列：一组标签与对应数据点。
 *
 * @param labels 标签集合（含 __name__ 指标名）
 * @param points 按时间排序的数据点
 */
public record Series(Map<String, String> labels, List<Point> points) {
}
