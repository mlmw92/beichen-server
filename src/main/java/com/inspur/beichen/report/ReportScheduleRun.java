package com.inspur.beichen.report;

/** 一次调度执行的结果。 */
public class ReportScheduleRun {
    public long at;
    public String reportId = "";
    public String error = "";
    public boolean manual;

    public ReportScheduleRun() {
    }

    public ReportScheduleRun(long at, String reportId, String error, boolean manual) {
        this.at = at;
        this.reportId = reportId == null ? "" : reportId;
        this.error = error == null ? "" : error;
        this.manual = manual;
    }
}
