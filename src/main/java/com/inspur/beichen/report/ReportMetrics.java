package com.inspur.beichen.report;

import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 报告所需的指标查询能力（包装 VmQueryClient，测试可替换为替身）。 */
public interface ReportMetrics {

    List<Series> queryRange(String node, String metric, Map<String, String> labels,
                            long startMs, long endMs, long stepMs);

    /** 取某指标全部序列的最新值；labels 可含 node 过滤。 */
    List<Series> queryAllLatest(String metric, Map<String, String> labels);

    /** 基于 VmQueryClient 的生产实现。 */
    final class VmReportMetrics implements ReportMetrics {
        private final VmQueryClient vm;

        public VmReportMetrics(VmQueryClient vm) {
            this.vm = vm;
        }

        @Override
        public List<Series> queryRange(String node, String metric, Map<String, String> labels,
                                       long startMs, long endMs, long stepMs) {
            return vm.queryRange(node, metric, labels, startMs, endMs, stepMs);
        }

        @Override
        public List<Series> queryAllLatest(String metric, Map<String, String> labels) {
            String node = null;
            Map<String, String> rest = new LinkedHashMap<>();
            if (labels != null) {
                for (Map.Entry<String, String> e : labels.entrySet()) {
                    if ("node".equals(e.getKey())) {
                        node = e.getValue();
                    } else if (e.getValue() != null) {
                        rest.put(e.getKey(), e.getValue());
                    }
                }
            }
            return vm.queryInstant(node, metric, rest);
        }
    }

    static double lastValue(Series s) {
        if (s == null || s.points() == null || s.points().isEmpty()) {
            return 0;
        }
        Point p = s.points().get(s.points().size() - 1);
        return p.value();
    }

    static String label(Series s, String key) {
        if (s == null || s.labels() == null) {
            return "";
        }
        String v = s.labels().get(key);
        return v == null ? "" : v;
    }

    static List<ReportData.LinePoint> toPoints(List<Series> series) {
        List<ReportData.LinePoint> out = new ArrayList<>();
        if (series == null || series.isEmpty()) {
            return out;
        }
        List<Point> pts = series.get(0).points();
        if (pts == null) {
            return out;
        }
        for (Point p : pts) {
            out.add(new ReportData.LinePoint(p.timestamp(), p.value()));
        }
        return out;
    }
}
