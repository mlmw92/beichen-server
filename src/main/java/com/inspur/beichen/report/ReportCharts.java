package com.inspur.beichen.report;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 自包含内联 SVG 图表（与英招 Go 版 charts.go 对齐，不依赖外部 JS）。 */
public final class ReportCharts {

    /** 趋势图横轴时间标签格式。 */
    private static final DateTimeFormatter SHORT_TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** 工具类，禁止实例化。 */
    private ReportCharts() {
    }

    /**
     * 根据节点统计与主机趋势生成内联 SVG 图表列表。
     *
     * @param nodes  节点统计列表
     * @param trends 主机资源趋势列表
     * @return 图表项列表（CPU 峰值柱状图、健康分布柱状图与各节点趋势折线图）
     */
    public static List<ReportData.ChartItem> buildCharts(List<ReportData.NodeStat> nodes,
                                                         List<ReportData.HostTrend> trends) {
        List<ReportData.ChartItem> charts = new ArrayList<>();
        List<BarItem> cpuItems = new ArrayList<>();
        if (nodes != null) {
            for (ReportData.NodeStat n : nodes) {
                cpuItems.add(new BarItem(n.name == null ? "" : n.name, n.cpuMax, statusColor(n.health)));
            }
        }
        String cpuTitle = "各主机 CPU 峰值使用率（%）";
        charts.add(chart(cpuTitle, "bar", barChart(cpuTitle, cpuItems, "%", 560, 260)));

        int healthy = 0, warning = 0, critical = 0, offline = 0;
        if (nodes != null) {
            for (ReportData.NodeStat n : nodes) {
                if (!"online".equals(n.status)) {
                    offline++;
                } else if ("healthy".equals(n.health)) {
                    healthy++;
                } else if ("warning".equals(n.health)) {
                    warning++;
                } else if ("critical".equals(n.health)) {
                    critical++;
                }
            }
        }
        List<BarItem> dist = List.of(
                new BarItem("健康", healthy, statusColor("healthy")),
                new BarItem("关注", warning, statusColor("warning")),
                new BarItem("预警", critical, statusColor("critical")),
                new BarItem("离线", offline, "#909399"));
        String distTitle = "主机健康状态分布";
        charts.add(chart(distTitle, "bar", barChart(distTitle, dist, "台", 560, 240)));

        if (trends != null) {
            for (ReportData.HostTrend t : trends) {
                boolean empty = isEmpty(t.cpu) && isEmpty(t.mem) && isEmpty(t.disk);
                if (empty) {
                    continue;
                }
                List<LineSeries> series = List.of(
                        new LineSeries("CPU", "#409eff", t.cpu),
                        new LineSeries("内存", "#e6a23c", t.mem),
                        new LineSeries("磁盘", "#f56c6c", t.disk));
                String title = "节点 " + (t.node == null ? "" : t.node) + " 资源使用趋势（%）";
                charts.add(chart(title, "line", lineChart(title, series, "%", 560, 260)));
            }
        }
        return charts;
    }

    /** 判断点列表是否为空。 */
    private static boolean isEmpty(List<ReportData.LinePoint> pts) {
        return pts == null || pts.isEmpty();
    }

    /** 构造图表项对象。 */
    private static ReportData.ChartItem chart(String title, String kind, String svg) {
        ReportData.ChartItem c = new ReportData.ChartItem();
        c.title = title;
        c.kind = kind;
        c.svg = svg;
        return c;
    }

    /** 健康状态对应的图表颜色，未知状态使用默认蓝色。 */
    public static String statusColor(String status) {
        if (status == null) {
            return "#409eff";
        }
        return switch (status) {
            case "healthy" -> "#67c23a";
            case "warning" -> "#e6a23c";
            case "critical" -> "#f56c6c";
            case "offline" -> "#909399";
            default -> "#409eff";
        };
    }

    /** 柱状图数据项。 */
    private record BarItem(String label, double value, String color) {
    }

    /** 折线图数据系列。 */
    private record LineSeries(String name, String color, List<ReportData.LinePoint> points) {
    }

    /** 生成折线图 SVG；无数据时返回空图表。 */
    private static String lineChart(String title, List<LineSeries> series, String unit,
                                    int width, int height) {
        final int padL = 46, padR = 14, padT = 30, padB = 30;
        int plotW = Math.max(40, width - padL - padR);
        int plotH = Math.max(40, height - padT - padB);
        boolean has = false;
        long tMin = 0, tMax = 0;
        double vMin = 0, vMax = 0;
        boolean allNonNeg = true;
        for (LineSeries s : series) {
            if (s.points == null) {
                continue;
            }
            for (ReportData.LinePoint p : s.points) {
                if (p.v < 0) {
                    allNonNeg = false;
                }
                if (!has) {
                    tMin = tMax = p.t;
                    vMin = vMax = p.v;
                    has = true;
                    continue;
                }
                if (p.t < tMin) tMin = p.t;
                if (p.t > tMax) tMax = p.t;
                if (p.v < vMin) vMin = p.v;
                if (p.v > vMax) vMax = p.v;
            }
        }
        if (!has) {
            return emptyChart(title, width, height, "暂无数据");
        }
        if (tMax == tMin) tMax = tMin + 1;
        if (vMax == vMin) vMax = vMin + 1;
        double pad = (vMax - vMin) * 0.12;
        vMin -= pad;
        vMax += pad;
        if (vMin < 0 && allNonNeg) {
            vMin = 0;
        }
        final long fTMin = tMin, fTMax = tMax;
        final double fVMin = vMin, fVMax = vMax;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" width=\"100%%\" preserveAspectRatio=\"xMidYMid meet\" font-family=\"-apple-system,Segoe UI,Roboto,Helvetica,Arial,sans-serif\">",
                width, height));
        sb.append(String.format(Locale.ROOT, "<rect x=\"0\" y=\"0\" width=\"%d\" height=\"%d\" fill=\"#fbfcfe\"/>", width, height));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"20\" font-size=\"14\" font-weight=\"600\" fill=\"#1f2d3d\">%s</text>",
                padL, escapeXml(title)));
        int div = 4;
        for (int i = 0; i <= div; i++) {
            double val = fVMin + (fVMax - fVMin) * i / div;
            double y = padT + (fVMax - val) / (fVMax - fVMin) * plotH;
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#eef1f6\" stroke-width=\"1\"/>",
                    padL, y, width - padR, y));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%d\" y=\"%.1f\" font-size=\"10\" fill=\"#9aa5b1\" text-anchor=\"end\" dominant-baseline=\"middle\">%s</text>",
                    padL - 6, y, formatNum(val)));
        }
        for (double frac : new double[]{0, 0.5, 1}) {
            long t = fTMin + (long) ((fTMax - fTMin) * frac);
            double x = padL + (double) (t - fTMin) / (double) (fTMax - fTMin) * plotW;
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"#9aa5b1\" text-anchor=\"middle\">%s</text>",
                    x, height - 10, escapeXml(shortTime(t))));
        }
        for (LineSeries s : series) {
            if (s.points == null || s.points.isEmpty()) {
                continue;
            }
            String color = s.color == null || s.color.isEmpty() ? "#409eff" : s.color;
            StringBuilder path = new StringBuilder();
            StringBuilder area = new StringBuilder();
            for (int j = 0; j < s.points.size(); j++) {
                ReportData.LinePoint p = s.points.get(j);
                double x = padL + (double) (p.t - fTMin) / (double) (fTMax - fTMin) * plotW;
                double y = padT + (fVMax - p.v) / (fVMax - fVMin) * plotH;
                path.append(j == 0 ? "M" : "L").append(String.format(Locale.ROOT, "%.1f %.1f", x, y));
                area.append(j == 0 ? "M" : "L").append(String.format(Locale.ROOT, "%.1f %.1f", x, y));
            }
            ReportData.LinePoint last = s.points.get(s.points.size() - 1);
            ReportData.LinePoint first = s.points.get(0);
            double xLast = padL + (double) (last.t - fTMin) / (double) (fTMax - fTMin) * plotW;
            double xFirst = padL + (double) (first.t - fTMin) / (double) (fTMax - fTMin) * plotW;
            double yMin = padT + (fVMax - fVMin) / (fVMax - fVMin) * plotH;
            area.append(String.format(Locale.ROOT, "L%.1f %.1f L%.1f %.1f Z", xLast, yMin, xFirst, yMin));
            sb.append(String.format(Locale.ROOT, "<path d=\"%s\" fill=\"%s\" fill-opacity=\"0.08\" stroke=\"none\"/>",
                    area, color));
            sb.append(String.format(Locale.ROOT,
                    "<path d=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"2\" stroke-linejoin=\"round\" stroke-linecap=\"round\"/>",
                    path, color));
            double yLast = padT + (fVMax - last.v) / (fVMax - fVMin) * plotH;
            sb.append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"2.5\" fill=\"%s\"/>",
                    xLast, yLast, color));
        }
        if (series.size() > 1) {
            int ly = padT - 4;
            int lx = width - padR;
            for (int i = series.size() - 1; i >= 0; i--) {
                LineSeries s = series.get(i);
                String color = s.color == null || s.color.isEmpty() ? "#409eff" : s.color;
                String label = s.name == null ? "" : s.name;
                lx -= 10 + label.length() * 7 + 14;
                sb.append(String.format(Locale.ROOT,
                        "<rect x=\"%d\" y=\"%d\" width=\"10\" height=\"10\" rx=\"2\" fill=\"%s\"/>",
                        lx, ly - 8, color));
                sb.append(String.format(Locale.ROOT,
                        "<text x=\"%d\" y=\"%d\" font-size=\"10\" fill=\"#5a6573\">%s</text>",
                        lx + 14, ly + 1, escapeXml(label)));
            }
        }
        sb.append("</svg>");
        return sb.toString();
    }

    /** 生成柱状图 SVG；无数据时返回空图表，纵轴上限取「好看」的整数刻度。 */
    private static String barChart(String title, List<BarItem> items, String unit, int width, int height) {
        final int padL = 46, padR = 14, padT = 30, padB = 46;
        int plotW = Math.max(40, width - padL - padR);
        int plotH = Math.max(40, height - padT - padB);
        if (items == null || items.isEmpty()) {
            return emptyChart(title, width, height, "暂无数据");
        }
        double vMax = items.get(0).value;
        for (BarItem it : items) {
            if (it.value > vMax) vMax = it.value;
        }
        if (vMax <= 0) vMax = 1;
        vMax = niceCeil(vMax);
        final double fVMax = vMax;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" width=\"100%%\" preserveAspectRatio=\"xMidYMid meet\" font-family=\"-apple-system,Segoe UI,Roboto,Helvetica,Arial,sans-serif\">",
                width, height));
        sb.append(String.format(Locale.ROOT, "<rect x=\"0\" y=\"0\" width=\"%d\" height=\"%d\" fill=\"#fbfcfe\"/>", width, height));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"20\" font-size=\"14\" font-weight=\"600\" fill=\"#1f2d3d\">%s</text>",
                padL, escapeXml(title)));
        int div = 4;
        for (int i = 0; i <= div; i++) {
            double val = fVMax * i / div;
            double y = padT + (fVMax - val) / fVMax * plotH;
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#eef1f6\" stroke-width=\"1\"/>",
                    padL, y, width - padR, y));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%d\" y=\"%.1f\" font-size=\"10\" fill=\"#9aa5b1\" text-anchor=\"end\" dominant-baseline=\"middle\">%s</text>",
                    padL - 6, y, formatNum(val)));
        }
        int n = items.size();
        double slot = (double) plotW / n;
        double barW = slot * 0.6;
        for (int i = 0; i < n; i++) {
            BarItem it = items.get(i);
            double x = padL + slot * i + (slot - barW) / 2;
            double y = padT + (fVMax - it.value) / fVMax * plotH;
            double h = (padT + plotH) - y;
            String color = it.color == null || it.color.isEmpty() ? "#409eff" : it.color;
            sb.append(String.format(Locale.ROOT,
                    "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"3\" fill=\"%s\"/>",
                    x, y, barW, h, color));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%.1f\" font-size=\"10\" fill=\"#3a4654\" text-anchor=\"middle\" font-weight=\"600\">%s</text>",
                    x + barW / 2, y - 5, formatNum(it.value)));
            String label = it.label == null ? "" : it.label;
            if (label.length() > 8) {
                label = label.substring(0, 8) + "…";
            }
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" font-size=\"10\" fill=\"#5a6573\" text-anchor=\"middle\">%s</text>",
                    x + barW / 2, height - 30, escapeXml(label)));
        }
        sb.append("</svg>");
        return sb.toString();
    }

    /** 表格内的迷你趋势图。 */
    public static String sparkline(List<ReportData.LinePoint> points, String color, int width, int height) {
        if (points == null || points.isEmpty()) {
            return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 120 34\" width=\"120\" height=\"34\"></svg>";
        }
        String c = color == null || color.isEmpty() ? "#409eff" : color;
        long tMin = points.get(0).t, tMax = points.get(0).t;
        double vMin = points.get(0).v, vMax = points.get(0).v;
        for (ReportData.LinePoint p : points) {
            if (p.t < tMin) tMin = p.t;
            if (p.t > tMax) tMax = p.t;
            if (p.v < vMin) vMin = p.v;
            if (p.v > vMax) vMax = p.v;
        }
        if (tMax == tMin) tMax = tMin + 1;
        if (vMax == vMin) vMax = vMin + 1;
        double pad = (vMax - vMin) * 0.15;
        vMin -= pad;
        vMax += pad;
        final long fTMin = tMin, fTMax = tMax;
        final double fVMin = vMin, fVMax = vMax;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" width=\"%d\" height=\"%d\">",
                width, height, width, height));
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < points.size(); i++) {
            ReportData.LinePoint p = points.get(i);
            double x = 2 + (double) (p.t - fTMin) / (double) (fTMax - fTMin) * (width - 4);
            double y = 2 + (fVMax - p.v) / (fVMax - fVMin) * (height - 4);
            path.append(i == 0 ? "M" : "L").append(String.format(Locale.ROOT, "%.1f %.1f", x, y));
        }
        sb.append(String.format(Locale.ROOT,
                "<path d=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"1.6\" stroke-linejoin=\"round\"/>",
                path, c));
        ReportData.LinePoint last = points.get(points.size() - 1);
        double xLast = 2 + (double) (last.t - fTMin) / (double) (fTMax - fTMin) * (width - 4);
        double yLast = 2 + (fVMax - last.v) / (fVMax - fVMin) * (height - 4);
        sb.append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"2\" fill=\"%s\"/>", xLast, yLast, c));
        sb.append("</svg>");
        return sb.toString();
    }

    /** 生成带「暂无数据」提示的空图表 SVG。 */
    private static String emptyChart(String title, int width, int height, String msg) {
        return String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" width=\"100%%\" font-family=\"-apple-system,Segoe UI,Roboto,Helvetica,Arial,sans-serif\"><rect x=\"0\" y=\"0\" width=\"%d\" height=\"%d\" fill=\"#fbfcfe\"/><text x=\"46\" y=\"20\" font-size=\"14\" font-weight=\"600\" fill=\"#1f2d3d\">%s</text><text x=\"%d\" y=\"%d\" font-size=\"12\" fill=\"#9aa5b1\" text-anchor=\"middle\">%s</text></svg>",
                width, height, width, height, escapeXml(title), width / 2, height / 2, escapeXml(msg));
    }

    /** 把数值向上取整到 1/2/2.5/5/10 乘以 10 的幂的刻度。 */
    private static double niceCeil(double v) {
        if (v <= 0) return 1;
        double pow = Math.pow(10, Math.floor(Math.log10(v)));
        double n = v / pow;
        double nice;
        if (n <= 1) nice = 1;
        else if (n <= 2) nice = 2;
        else if (n <= 2.5) nice = 2.5;
        else if (n <= 5) nice = 5;
        else nice = 10;
        return nice * pow;
    }

    /** 坐标轴数值格式化：绝对值 ≥100 取整，否则保留一位小数。 */
    private static String formatNum(double v) {
        if (Math.abs(v) >= 100) {
            return String.format(Locale.ROOT, "%.0f", v);
        }
        return String.format(Locale.ROOT, "%.1f", v);
    }

    /** 毫秒时间戳格式化为短时间标签。 */
    private static String shortTime(long ms) {
        return SHORT_TIME.format(Instant.ofEpochMilli(ms));
    }

    /** 转义 XML 特殊字符，防止标题/标签破坏 SVG 或注入脚本。 */
    static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
