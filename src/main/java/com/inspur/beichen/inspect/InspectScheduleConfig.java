package com.inspur.beichen.inspect;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 周期化巡检配置（含运行状态）。
 *
 * <p>运行状态与配置同文件：它必须跨重启保留，否则频繁重启的机器每次启动都会重新触发一轮
 * （巡检是重操作：遍历资产 + 写快照）。</p>
 */
public class InspectScheduleConfig {

    /** 默认间隔（小时）。 */
    public static final int DEFAULT_INTERVAL_HOURS = 24;
    /** 最大间隔（小时，30 天）。 */
    public static final int MAX_INTERVAL_HOURS = 720;

    /** 是否启用周期巡检。 */
    public boolean enabled;
    /** 执行间隔（小时），1..720。 */
    public int intervalHours = DEFAULT_INTERVAL_HOURS;

    /** 与手动巡检的请求体同构：定时巡检 = 用保存者的范围重复执行那次巡检。 */
    public String type;
    /** 台账筛选：节点名。 */
    public String node;
    /** 台账筛选：关键词。 */
    public String keyword;
    /** 显式关注字段列表。 */
    public List<String> fields = new ArrayList<>();

    /** 保存时由保存者身份折算出的范围快照；客户端提交的范围一律被服务端覆盖。 */
    public ScopeSnapshot scope = new ScopeSnapshot();

    // ---- 运行状态（调度器维护，界面只读）----
    /** 上次执行时间。 */
    public long lastRunAt;
    /** 上次巡检运行 ID。 */
    public long lastRunId;
    /** 上次是否为手动触发。 */
    public boolean lastManual;
    /** 上次错误信息（空串表示成功）。 */
    public String lastError = "";
    /** 上次修改人。 */
    public String lastChangedBy = "";
    /** 上次修改时间。 */
    public long lastChangedAt;

    /** 归一化间隔、去重字段并规范化范围快照。 */
    public void normalize() {
        if (intervalHours <= 0) {
            intervalHours = DEFAULT_INTERVAL_HOURS;
        }
        if (intervalHours > MAX_INTERVAL_HOURS) {
            intervalHours = MAX_INTERVAL_HOURS;
        }
        LinkedHashSet<String> deduped = new LinkedHashSet<>();
        if (fields != null) {
            for (String f : fields) {
                if (f != null && !f.isBlank()) {
                    deduped.add(f.trim());
                }
            }
        }
        fields = new ArrayList<>(deduped);
        if (scope == null) {
            scope = new ScopeSnapshot();
        }
        scope.normalize();
    }
}
