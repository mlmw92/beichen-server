package com.inspur.beichen.report;

/** 报告调度现状（供前端展示）。 */
public class ReportScheduleStatus {
    public ReportScheduleConfig config;
    public ReportScheduleRun last;
    public long nextAt;

    public ReportScheduleStatus() {
    }

    public ReportScheduleStatus(ReportScheduleConfig config, ReportScheduleRun last, long nextAt) {
        this.config = config;
        this.last = last;
        this.nextAt = nextAt;
    }
}
