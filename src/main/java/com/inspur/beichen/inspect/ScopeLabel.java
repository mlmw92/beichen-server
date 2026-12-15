package com.inspur.beichen.inspect;

/**
 * 范围快照里的一个业务标签选择器；字段名属于配置的一部分，与查询结构在边界上映射一次。
 *
 * @param key   标签键
 * @param value 标签值
 */
public record ScopeLabel(String key, String value) {
}
