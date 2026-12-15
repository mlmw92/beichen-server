package com.inspur.beichen.report;

import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.inspect.InspectStore;

import java.util.ArrayList;
import java.util.List;

/** ReportAssets 的生产实现：适配 AssetStore 与 InspectStore 的报告聚合查询。 */
public class StoreReportAssets implements ReportAssets {

    /** 资产台账存储。 */
    private final AssetStore assets;
    /** 巡检记录存储。 */
    private final InspectStore inspect;

    /** 构造适配器。 */
    public StoreReportAssets(AssetStore assets, InspectStore inspect) {
        this.assets = assets;
        this.inspect = inspect;
    }

    /** 把报告侧过滤条件转换为 AssetStore 的查询过滤条件。 */
    private static AssetStore.ReportFilter toStore(AssetFilter f) {
        List<AssetStore.LabelSelector> labels = null;
        if (f.labels() != null) {
            labels = new ArrayList<>(f.labels().size());
            for (LabelSelector l : f.labels()) {
                labels.add(new AssetStore.LabelSelector(l.key(), l.value()));
            }
        }
        return new AssetStore.ReportFilter(f.typeKey(), f.nodes(), labels, f.staleBefore());
    }

    /** 适配资产统计查询。 */
    @Override
    public AssetStats stats(AssetFilter filter, long changesSince) {
        AssetStore.ReportStats s = assets.reportStats(toStore(filter), changesSince);
        return new AssetStats(s.total(), s.missing(), s.noOwner(), s.conflict(),
                s.ignored(), s.changes());
    }

    /** 适配关系总览查询。 */
    @Override
    public LinkOverview linkOverview(AssetFilter scope) {
        AssetStore.LinkOverview ov = assets.linkOverview(toStore(scope));
        List<LinkGroup> groups = new ArrayList<>();
        if (ov.groups() != null) {
            for (AssetStore.LinkGroup g : ov.groups()) {
                groups.add(new LinkGroup(g.fromType(), g.kind(), g.toType(), g.source(), g.count()));
            }
        }
        return new LinkOverview(ov.totalLinks(), ov.assetsWithoutLinks(), groups);
    }

    /** 适配限定节点范围的巡检运行记录查询。 */
    @Override
    public List<InspectRun> inspectRunsInNodes(int limit, List<String> nodes) {
        List<com.inspur.beichen.inspect.InspectRun> runs = inspect.runsInNodes(limit, nodes);
        List<InspectRun> out = new ArrayList<>(runs.size());
        for (com.inspur.beichen.inspect.InspectRun r : runs) {
            out.add(new InspectRun(r.id(), r.startedAt(), r.actor(), r.assets(),
                    r.baselined(), r.findings(), r.truncated()));
        }
        return out;
    }

    /** 适配某次巡检在限定节点范围内的发现查询。 */
    @Override
    public FindingsResult inspectFindingsInNodes(long runId, int limit, List<String> nodes) {
        InspectStore.FindingsResult r = inspect.findingsInNodes(runId, limit, nodes);
        List<InspectFinding> out = new ArrayList<>();
        if (r.findings() != null) {
            for (com.inspur.beichen.inspect.InspectFinding f : r.findings()) {
                out.add(new InspectFinding(f.level()));
            }
        }
        return new FindingsResult(out, r.visible());
    }

    /** 适配资产计数查询。 */
    @Override
    public int count(AssetFilter filter) {
        return assets.countAssets(toStore(filter));
    }
}
