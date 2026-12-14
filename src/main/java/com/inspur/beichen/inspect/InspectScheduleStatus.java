package com.inspur.beichen.inspect;

/** 周期化巡检的调度现状：配置 + 上次结果 + 下次预计执行时间（未启用时为 0）。 */
public record InspectScheduleStatus(InspectScheduleConfig config, InspectScheduleRun last, long nextAt) {
}
