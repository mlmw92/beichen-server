package com.inspur.beichen.alert;

import java.util.List;
import java.util.Map;

/**
 * 抑制规则：存在满足 source 且处于 firing 的告警时，
 * 抑制满足 target 且 equal 标签取值相等的告警（仍记录，但不通知）。
 *
 * @param source 源告警匹配条件
 * @param target 被抑制告警匹配条件
 * @param equal  需取值相等的标签列表
 */
public record InhibitRule(MatchSet source, MatchSet target, List<String> equal) {

    public InhibitRule {
        source = source == null ? new MatchSet(Map.of(), Map.of()) : source;
        target = target == null ? new MatchSet(Map.of(), Map.of()) : target;
        equal = equal == null ? List.of() : List.copyOf(equal);
    }
}
