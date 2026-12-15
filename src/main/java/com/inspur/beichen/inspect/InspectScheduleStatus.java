package com.inspur.beichen.inspect;

/**
 * 周期化巡检的调度现状：配置 + 上次结果 + 下次预计执行时间（未启用时为 0）。
 *
 * @param config 巡检配置
 * @param last   上次执行结果
 * @param nextAt 下次预计执行时间戳
 */
public record InspectScheduleStatus(InspectScheduleConfig config, InspectScheduleRun last, long nextAt) {
}
