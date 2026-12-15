package com.inspur.beichen.report;

import com.inspur.beichen.inspect.ScopeSnapshot;

import java.util.List;

/** 报告调度配置（同一份文档里同时保存运行状态，跨重启保留）。 */
public class ReportScheduleConfig {
    /** 是否启用周期报告。 */
    public boolean enabled;
    /** 报告类型：daily | weekly | monthly。 */
    public String type = "";
    /** 生成间隔（小时），1..720。 */
    public int intervalHours;
    /** 保存时按保存者身份折算的范围快照；null 表示旧配置，按不限范围处理。 */
    public ScopeSnapshot scope;
    /** 保存者登录名（执行时用它重新折算范围与权限）。 */
    public String savedBy = "";
    /** 保存时选中的章节；空 = 全选。 */
    public List<String> sections;

    // ---- 运行状态（由调度器维护） ----
    /** 上次运行时间戳（毫秒）。 */
    public long lastRunAt;
    /** 上次生成的报告 ID。 */
    public String lastReportId = "";
    /** 上次运行错误信息。 */
    public String lastError = "";

    /** 校正非法取值而不是报错拒绝：未知类型回落到 weekly，间隔夹到 1..720。 */
    public void normalize() {
        if (type == null || !List.of("daily", "weekly", "monthly").contains(type)) {
            type = "weekly";
        }
        if (intervalHours <= 0) {
            intervalHours = ReportScheduler.DEFAULT_INTERVAL_HOURS;
        }
        if (intervalHours > ReportScheduler.MAX_INTERVAL_HOURS) {
            intervalHours = ReportScheduler.MAX_INTERVAL_HOURS;
        }
    }
}
