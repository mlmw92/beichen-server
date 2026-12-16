package com.inspur.beichen.retention;

/**
 * 本地数据保留策略（与 Go 版 {@code retention.Config} 字段一致，Web 端可改、保存即热生效）。
 *
 * <p>字段不设初始值：从配置文档加载时先取 {@link #defaults()} 再覆盖已写字段，
 * 避免新增保留类后存量配置缺字段被解成 0（0 表示不清理该类）；
 * PUT 接口直接按请求体反序列化，缺字段即 0/false，与 Go 版解码行为一致。</p>
 */
public class RetentionConfig {

    /** 是否启用自动周期清理；手动「立即清理」不受该开关限制。 */
    public boolean enabled;
    /** 已处置告警记录的保留天数；0 表示不清理该类。 */
    public int acksDays;
    /** 巡检报告的保留天数；0 表示不清理该类。 */
    public int reportsDays;
    /** 审计事件的保留天数；0 表示不清理该类。 */
    public int auditDays;
    /** 集中日志的保留天数；0 表示不清理该类。 */
    public int logsDays;
    /** 自动清理周期（小时）。 */
    public int intervalHours;

    /** 返回默认保留策略。 */
    public static RetentionConfig defaults() {
        RetentionConfig c = new RetentionConfig();
        c.enabled = true;
        c.acksDays = 90;
        c.reportsDays = 180;
        c.auditDays = 180;
        c.logsDays = 7;
        c.intervalHours = 24;
        return c;
    }

    /** 归一化：天数负数夹到 0，自动清理周期小于 1 小时回退默认 24 小时。 */
    public void normalize() {
        if (acksDays < 0) {
            acksDays = 0;
        }
        if (reportsDays < 0) {
            reportsDays = 0;
        }
        if (auditDays < 0) {
            auditDays = 0;
        }
        if (logsDays < 0) {
            logsDays = 0;
        }
        if (intervalHours < 1) {
            intervalHours = 24;
        }
    }

    /** 返回配置副本。 */
    public RetentionConfig copy() {
        RetentionConfig c = new RetentionConfig();
        c.enabled = enabled;
        c.acksDays = acksDays;
        c.reportsDays = reportsDays;
        c.auditDays = auditDays;
        c.logsDays = logsDays;
        c.intervalHours = intervalHours;
        return c;
    }
}
