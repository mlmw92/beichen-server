package com.inspur.beichen.report;

import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.inspect.InspectStore;

import java.util.ArrayList;
import java.util.List;

/** ReportAssets 的生产实现：适配 AssetStore 与 InspectStore 的报告聚合查询。 */
public class StoreReportAssets implements ReportAssets {

    private final AssetStore assets;
    private final InspectStore inspect;

    public StoreReportAssets(AssetStore assets, InspectStore inspect) {
        this.assets = assets;
        this.inspect = inspect;
    }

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

    @Override
    public AssetStats stats(AssetFilter filter, long changesSince) {
        AssetStore.ReportStats s = assets.reportStats(toStore(filter), changesSince);
        return new AssetStats(s.total(), s.missing(), s.noOwner(), s.conflict(),
                s.ignored(), s.changes());
    }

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

    @Override
    public int count(AssetFilter filter) {
        return assets.countAssets(toStore(filter));
    }
}
