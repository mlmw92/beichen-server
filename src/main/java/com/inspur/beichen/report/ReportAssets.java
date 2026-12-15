package com.inspur.beichen.report;

import java.util.List;

/** 报告需要的台账聚合能力（窄接口，便于测试钉住范围下推）。 */
public interface ReportAssets {

    /**
     * 报告取数条件；nodes/labels 三态：null=不限制，空列表=受限且恒空。
     *
     * @param typeKey     资产类型键
     * @param nodes       允许的节点列表
     * @param labels      允许的业务标签选择器
     * @param staleBefore 陈旧判定时间阈值（毫秒），0 表示不判定
     */
    record AssetFilter(String typeKey, List<String> nodes, List<LabelSelector> labels, long staleBefore) {
        /** 不启用陈旧判定的便捷构造。 */
        public AssetFilter(String typeKey, List<String> nodes, List<LabelSelector> labels) {
            this(typeKey, nodes, labels, 0);
        }
    }

    /** 业务标签选择器：key=value。 */
    record LabelSelector(String key, String value) {
    }

    /**
     * 资产统计。
     *
     * @param total     资产总数
     * @param missing   缺失关键信息数
     * @param noOwner   无负责人数
     * @param conflict  冲突数
     * @param ignored   已忽略数
     * @param changes   近期变更数
     */
    record AssetStats(int total, int missing, int noOwner, int conflict, int ignored, int changes) {
    }

    /**
     * 关系分组统计。
     *
     * @param fromType 源资产类型
     * @param kind     关系类型
     * @param toType   目标资产类型
     * @param source   关系来源
     * @param count    关系条数
     */
    record LinkGroup(String fromType, String kind, String toType, String source, int count) {
    }

    /**
     * 关系总览。
     *
     * @param totalLinks         关系总数
     * @param assetsWithoutLinks 无任何关系的资产数
     * @param groups             按类型/来源聚合的分组
     */
    record LinkOverview(int totalLinks, int assetsWithoutLinks, List<LinkGroup> groups) {
    }

    /**
     * 台账巡检运行记录。
     *
     * @param id        运行 ID
     * @param startedAt 开始时间戳
     * @param actor     执行者
     * @param assets    巡检资产数
     * @param baselined 已建基线数
     * @param findings  发现数
     * @param truncated 是否被截断
     */
    record InspectRun(long id, long startedAt, String actor, int assets, int baselined,
                      int findings, boolean truncated) {
    }

    /** 巡检发现（仅需要级别）。 */
    record InspectFinding(String level) {
    }

    /**
     * 巡检发现结果。
     *
     * @param findings 发现列表
     * @param visible  当前身份是否可见
     */
    record FindingsResult(List<InspectFinding> findings, boolean visible) {
    }

    /** 统计指定条件下的资产数量并汇总变更。 */
    AssetStats stats(AssetFilter filter, long changesSince);

    /** 统计关系总览。 */
    LinkOverview linkOverview(AssetFilter scope);

    /** 查询限定节点范围内最近的巡检运行记录。 */
    List<InspectRun> inspectRunsInNodes(int limit, List<String> nodes);

    /** 查询某次巡检在限定节点范围内的发现。 */
    FindingsResult inspectFindingsInNodes(long runId, int limit, List<String> nodes);

    /** 统计符合过滤条件的资产数。 */
    int count(AssetFilter filter);
}
