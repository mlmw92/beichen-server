package com.inspur.beichen.report;

import java.util.List;

/** 报告需要的台账聚合能力（窄接口，便于测试钉住范围下推）。 */
public interface ReportAssets {

    /** 报告取数条件；nodes/labels 三态：null=不限制，空列表=受限且恒空。 */
    record AssetFilter(String typeKey, List<String> nodes, List<LabelSelector> labels, long staleBefore) {
        public AssetFilter(String typeKey, List<String> nodes, List<LabelSelector> labels) {
            this(typeKey, nodes, labels, 0);
        }
    }

    record LabelSelector(String key, String value) {
    }

    record AssetStats(int total, int missing, int noOwner, int conflict, int ignored, int changes) {
    }

    record LinkGroup(String fromType, String kind, String toType, String source, int count) {
    }

    record LinkOverview(int totalLinks, int assetsWithoutLinks, List<LinkGroup> groups) {
    }

    record InspectRun(long id, long startedAt, String actor, int assets, int baselined,
                      int findings, boolean truncated) {
    }

    record InspectFinding(String level) {
    }

    record FindingsResult(List<InspectFinding> findings, boolean visible) {
    }

    AssetStats stats(AssetFilter filter, long changesSince);

    LinkOverview linkOverview(AssetFilter scope);

    List<InspectRun> inspectRunsInNodes(int limit, List<String> nodes);

    FindingsResult inspectFindingsInNodes(long runId, int limit, List<String> nodes);

    int count(AssetFilter filter);
}
