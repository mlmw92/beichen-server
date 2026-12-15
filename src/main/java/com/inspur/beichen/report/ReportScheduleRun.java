package com.inspur.beichen.report;

/** 一次调度执行的结果。 */
public class ReportScheduleRun {
    /** 执行时间戳（毫秒）。 */
    public long at;
    /** 生成的报告 ID。 */
    public String reportId = "";
    /** 错误信息。 */
    public String error = "";
    /** 是否手动触发。 */
    public boolean manual;

    /** 无参构造。 */
    public ReportScheduleRun() {
    }

    /** 构造执行结果，null 字符串归一化为空字符串。 */
    public ReportScheduleRun(long at, String reportId, String error, boolean manual) {
        this.at = at;
        this.reportId = reportId == null ? "" : reportId;
        this.error = error == null ? "" : error;
        this.manual = manual;
    }
}
