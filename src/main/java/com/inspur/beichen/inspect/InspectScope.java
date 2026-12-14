package com.inspur.beichen.inspect;

import java.util.List;

/**
 * 一次配置巡检的范围：沿用台账筛选（类型 / 节点 / 关键词）与显式关注字段。
 *
 * <p>字段全可省：全空等价于「全部资产、默认关注字段」。显式 fields 一旦给出，
 * 就只比对点名的字段，不再做运行态排除——那是调用方自己点名的。</p>
 */
public record InspectScope(String type, String node, String keyword, List<String> fields) {
}
