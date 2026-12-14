package com.inspur.beichen.inspect;

/**
 * 一次周期巡检的执行结果。
 *
 * <p>{@code error} 非空表示本轮未执行或执行失败（含范围解析不到 / 已收窄为空 / 上一次未完成），
 * 与「跑了但没差异」是两件事。</p>
 */
public record InspectScheduleRun(long at, long runId, String error, boolean manual,
                                 String actor, int assets, int findings, boolean truncated) {
}
