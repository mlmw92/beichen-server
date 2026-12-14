package com.inspur.beichen.inspect;

/**
 * 一次配置巡检的结果头。
 *
 * <p>{@code baselined} 是本次「首次建立基线、无法比对」的资产数：界面据此解释
 * 「为什么第一次没有差异」——未知不等于不合规。</p>
 */
public record InspectRun(long id, String scope, String actor, long startedAt,
                         int assets, int baselined, int findings, boolean truncated) {
}
