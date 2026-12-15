package com.inspur.beichen.alert;

import java.util.List;

/**
 * 告警分组配置：相同 groupBy 标签的告警合并为一组，首次等待 groupWait，
 * 之后每 groupInterval 汇总一次通知。
 *
 * <p>收敛（converge）默认开启：开启后以 convergeBy 取代 groupBy 作为聚类维度，
 * 让同规则、同级别的多节点告警合并进同一组，避免通知风暴。</p>
 */
public class GroupingConfig {

    /** 是否启用分组。 */
    public boolean enabled;
    /** 分组维度标签键，默认 name。 */
    public List<String> groupBy = new java.util.ArrayList<>();
    /** 首次分组等待时长（如 30s）。 */
    public String groupWait = "";
    /** 后续汇总间隔（如 5m）。 */
    public String groupInterval = "";
    /** null 表示未配置（默认开启）；显式 false 才关闭。 */
    public Boolean converge;
    /** 收敛聚类维度，默认 rule + severity。 */
    public List<String> convergeBy = new java.util.ArrayList<>();
    /** 收敛窗口（如 10m）。 */
    public String convergeWindow = "";
    /** 收敛摘要中保留的 Top N 明细条数，范围 1~20，默认 5。 */
    public int headCount;

    /** 无参构造，字段默认值需显式调用 {@link #normalize()} 生效。 */
    public GroupingConfig() {
    }

    /**
     * 构造并归一化分组配置。
     *
     * @param enabled        是否启用分组
     * @param groupBy        分组维度
     * @param groupWait      首次等待时长
     * @param groupInterval  后续汇总间隔
     * @param converge       是否收敛（null 视为开启）
     * @param convergeBy     收敛聚类维度
     * @param convergeWindow 收敛窗口
     * @param headCount      摘要明细条数
     */
    public GroupingConfig(boolean enabled, List<String> groupBy, String groupWait,
                          String groupInterval, Boolean converge, List<String> convergeBy,
                          String convergeWindow, int headCount) {
        this.enabled = enabled;
        this.groupBy = groupBy;
        this.groupWait = groupWait;
        this.groupInterval = groupInterval;
        this.converge = converge;
        this.convergeBy = convergeBy;
        this.convergeWindow = convergeWindow;
        this.headCount = headCount;
        normalize();
    }

    /** 收敛是否生效：未配置时默认开启。 */
    public boolean convergeEnabled() {
        return converge == null || converge;
    }

    /** 补齐默认值并收敛到合法区间；load 与 Save 共用，保证返回值即生效值。 */
    public void normalize() {
        if (groupBy == null || groupBy.isEmpty()) {
            groupBy = List.of("name");
        }
        if (groupWait == null || groupWait.isBlank()) {
            groupWait = "30s";
        }
        if (groupInterval == null || groupInterval.isBlank()) {
            groupInterval = "5m";
        }
        if (converge == null) {
            converge = true;
        }
        if (convergeBy == null || convergeBy.isEmpty()) {
            convergeBy = List.of("rule", "severity");
        }
        if (convergeWindow == null || convergeWindow.isBlank()) {
            convergeWindow = "10m";
        }
        if (headCount <= 0) {
            headCount = 5;
        }
        if (headCount > 20) {
            headCount = 20;
        }
    }

    /** 是否启用分组。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 是否启用分组（record 风格访问器）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 分组维度。 */
    public List<String> groupBy() {
        return groupBy;
    }

    /** 首次等待时长。 */
    public String groupWait() {
        return groupWait;
    }

    /** 后续汇总间隔。 */
    public String groupInterval() {
        return groupInterval;
    }

    /** 是否收敛（原始配置值，null 表示未配置）。 */
    public Boolean converge() {
        return converge;
    }

    /** 收敛聚类维度。 */
    public List<String> convergeBy() {
        return convergeBy;
    }

    /** 收敛窗口。 */
    public String convergeWindow() {
        return convergeWindow;
    }

    /** 摘要明细条数。 */
    public int headCount() {
        return headCount;
    }

    /** 分组维度（JavaBean 访问器）。 */
    public List<String> getGroupBy() {
        return groupBy;
    }

    /** 首次等待时长（JavaBean 访问器）。 */
    public String getGroupWait() {
        return groupWait;
    }

    /** 后续汇总间隔（JavaBean 访问器）。 */
    public String getGroupInterval() {
        return groupInterval;
    }

    /** 是否收敛（JavaBean 访问器）。 */
    public Boolean getConverge() {
        return converge;
    }

    /** 收敛聚类维度（JavaBean 访问器）。 */
    public List<String> getConvergeBy() {
        return convergeBy;
    }

    /** 收敛窗口（JavaBean 访问器）。 */
    public String getConvergeWindow() {
        return convergeWindow;
    }

    /** 摘要明细条数（JavaBean 访问器）。 */
    public int getHeadCount() {
        return headCount;
    }

    /** 按全部字段值比较分组配置。 */
    @Override
    public boolean equals(Object other) {
        if (!(other instanceof GroupingConfig c)) {
            return false;
        }
        return enabled == c.enabled && headCount == c.headCount
                && java.util.Objects.equals(groupBy, c.groupBy)
                && java.util.Objects.equals(groupWait, c.groupWait)
                && java.util.Objects.equals(groupInterval, c.groupInterval)
                && java.util.Objects.equals(converge, c.converge)
                && java.util.Objects.equals(convergeBy, c.convergeBy)
                && java.util.Objects.equals(convergeWindow, c.convergeWindow);
    }

    /** 按全部字段值计算哈希，与 {@link #equals(Object)} 保持一致。 */
    @Override
    public int hashCode() {
        return java.util.Objects.hash(enabled, groupBy, groupWait, groupInterval, converge,
                convergeBy, convergeWindow, headCount);
    }
}
