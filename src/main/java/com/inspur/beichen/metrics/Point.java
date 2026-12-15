package com.inspur.beichen.metrics;

/**
 * 时序数据点。
 *
 * @param timestamp 毫秒时间戳
 * @param value     数值
 */
public record Point(long timestamp, double value) {
}
