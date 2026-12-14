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

    public boolean enabled;
    public List<String> groupBy = new java.util.ArrayList<>();
    public String groupWait = "";
    public String groupInterval = "";
    /** null 表示未配置（默认开启）；显式 false 才关闭。 */
    public Boolean converge;
    public List<String> convergeBy = new java.util.ArrayList<>();
    public String convergeWindow = "";
    public int headCount;

    public GroupingConfig() {
    }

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

    public boolean isEnabled() {
        return enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public List<String> groupBy() {
        return groupBy;
    }

    public String groupWait() {
        return groupWait;
    }

    public String groupInterval() {
        return groupInterval;
    }

    public Boolean converge() {
        return converge;
    }

    public List<String> convergeBy() {
        return convergeBy;
    }

    public String convergeWindow() {
        return convergeWindow;
    }

    public int headCount() {
        return headCount;
    }

    public List<String> getGroupBy() {
        return groupBy;
    }

    public String getGroupWait() {
        return groupWait;
    }

    public String getGroupInterval() {
        return groupInterval;
    }

    public Boolean getConverge() {
        return converge;
    }

    public List<String> getConvergeBy() {
        return convergeBy;
    }

    public String getConvergeWindow() {
        return convergeWindow;
    }

    public int getHeadCount() {
        return headCount;
    }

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

    @Override
    public int hashCode() {
        return java.util.Objects.hash(enabled, groupBy, groupWait, groupInterval, converge,
                convergeBy, convergeWindow, headCount);
    }
}
