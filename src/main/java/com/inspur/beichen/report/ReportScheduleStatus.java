package com.inspur.beichen.report;

/** 报告调度现状（供前端展示）。 */
public class ReportScheduleStatus {
    /** 当前调度配置。 */
    public ReportScheduleConfig config;
    /** 上次运行结果（未运行过为 null）。 */
    public ReportScheduleRun last;
    /** 下次计划运行时间戳（未启用为 0）。 */
    public long nextAt;

    /** 无参构造。 */
    public ReportScheduleStatus() {
    }

    /** 构造调度现状。 */
    public ReportScheduleStatus(ReportScheduleConfig config, ReportScheduleRun last, long nextAt) {
        this.config = config;
        this.last = last;
        this.nextAt = nextAt;
    }
}
