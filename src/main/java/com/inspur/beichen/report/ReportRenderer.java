package com.inspur.beichen.report;

import com.inspur.beichen.security.SecurityEvent;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 将报告数据渲染为自包含 HTML（与英招 Go 版 template.html 对齐）。 */
public final class ReportRenderer {

    /** 报告内完整时间格式（系统时区）。 */
    private static final DateTimeFormatter FULL_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    /** 工具类，禁止实例化。 */
    private ReportRenderer() {
    }

    /**
     * 把报告数据渲染为完整自包含 HTML 文档（样式内联，无外部依赖）。
     *
     * @param data 报告数据，null 时按空报告渲染
     * @return HTML 字符串
     */
    public static String render(ReportData data) {
        if (data == null) {
            data = new ReportData();
        }
        StringBuilder h = new StringBuilder(16384);
        h.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n")
                .append("<meta charset=\"utf-8\" />\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\" />\n")
                .append("<title>巡检报告</title>\n<style>\n")
                .append(":root{--bg:#f4f6fa;--card:#ffffff;--line:#ebeef5;--text:#1f2d3d;--dim:#8492a6;--blue:#409eff;--green:#67c23a;--orange:#e6a23c;--red:#f56c6c;--gray:#909399;}")
                .append("*{box-sizing:border-box;}")
                .append("body{margin:0;background:var(--bg);color:var(--text);font-family:-apple-system,BlinkMacSystemFont,\"Segoe UI\",Roboto,\"Helvetica Neue\",\"PingFang SC\",\"Microsoft YaHei\",sans-serif;font-size:14px;line-height:1.6;}")
                .append(".wrap{max-width:1100px;margin:0 auto;padding:28px 22px 60px;}")
                .append(".hero{background:linear-gradient(135deg,#2b5876,#4e4376);color:#fff;border-radius:14px;padding:26px 30px;}")
                .append(".hero h1{margin:0;font-size:24px;font-weight:700;letter-spacing:1px;}")
                .append(".hero .meta{margin-top:10px;font-size:13px;opacity:.92;display:flex;gap:24px;flex-wrap:wrap;}")
                .append(".cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:14px;margin:22px 0;}")
                .append(".stat{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:14px 16px;}")
                .append(".stat .k{font-size:12px;color:var(--dim);}")
                .append(".stat .v{font-size:22px;font-weight:700;margin-top:4px;}")
                .append(".stat .v small{font-size:12px;color:var(--dim);font-weight:400;}")
                .append(".section{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:20px 22px;margin-bottom:22px;}")
                .append(".section h2{font-size:17px;margin:0 0 6px;display:flex;align-items:center;gap:8px;}")
                .append(".section h2::before{content:\"\";width:4px;height:16px;background:var(--blue);border-radius:2px;}")
                .append(".section .desc{color:var(--dim);font-size:12.5px;margin:0 0 14px;}")
                .append(".chart-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(340px,1fr));gap:16px;}")
                .append(".chart-card{border:1px solid var(--line);border-radius:12px;padding:10px;background:#fbfcfe;}")
                .append("table{width:100%;border-collapse:collapse;font-size:13px;}")
                .append("th,td{padding:9px 10px;text-align:left;border-bottom:1px solid var(--line);vertical-align:middle;}")
                .append("th{background:#f7f9fc;color:var(--dim);font-weight:600;font-size:12px;white-space:nowrap;}")
                .append(".badge{display:inline-block;padding:2px 10px;border-radius:20px;font-size:12px;font-weight:600;color:#fff;}")
                .append(".badge-healthy,.badge-info{background:var(--green);}")
                .append(".badge-warning{background:var(--orange);}")
                .append(".badge-critical{background:var(--red);}")
                .append(".badge-offline{background:var(--gray);}")
                .append(".badge-sev-critical{background:var(--red);}")
                .append(".badge-sev-warning{background:var(--orange);}")
                .append(".badge-sev-info{background:var(--blue);}")
                .append(".cmp.good{color:var(--green);font-weight:600;}")
                .append(".cmp.bad{color:var(--red);font-weight:600;}")
                .append(".cmp.flat{color:var(--dim);}")
                .append(".tag{display:inline-block;padding:1px 8px;border-radius:6px;background:#eef2f7;color:#5a6573;font-size:12px;margin-right:4px;}")
                .append(".findings{display:flex;flex-direction:column;gap:12px;}")
                .append(".finding{border:1px solid var(--line);border-left-width:4px;border-radius:10px;padding:14px 16px;background:#fcfdff;}")
                .append(".finding.critical{border-left-color:var(--red);}")
                .append(".finding.warning{border-left-color:var(--orange);}")
                .append(".finding.info{border-left-color:var(--blue);}")
                .append(".finding .f-head{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:6px;}")
                .append(".finding .f-title{font-size:15px;font-weight:700;}")
                .append(".finding .f-res{font-size:12px;color:var(--dim);}")
                .append(".finding .f-body{font-size:13px;}")
                .append(".finding .f-body p{margin:6px 0;}")
                .append(".finding .f-body .lab{font-weight:600;color:#34495e;}")
                .append(".muted{color:var(--dim);}")
                .append(".empty{color:var(--dim);font-size:13px;padding:8px 0;}")
                .append(".footer{text-align:center;color:var(--dim);font-size:12px;margin-top:30px;}")
                .append("@page{size:A4 portrait;margin:14mm 12mm;}")
                .append("</style>\n</head>\n<body>\n<div class=\"wrap\">\n");

        // hero
        h.append("<div class=\"hero\">\n<h1>系统巡检报告</h1>\n<div class=\"meta\">\n");
        h.append("<span><b>统计周期：</b>").append(esc(data.period)).append("</span>\n");
        h.append("<span><b>生成时间：</b>").append(fmtTime(data.generatedAt)).append("</span>\n");
        if (data.scope != null) {
            h.append("<span><b>生成者：</b>")
                    .append(data.scope.actor == null || data.scope.actor.isEmpty() ? "—" : esc(data.scope.actor))
                    .append("</span>\n");
            h.append("<span><b>覆盖范围：</b>").append(esc(data.scope.desc)).append("</span>\n");
        }
        if (data.skipped != null && !data.skipped.isEmpty()) {
            h.append("<span><b>已跳过章节：</b>");
            for (int i = 0; i < data.skipped.size(); i++) {
                if (i > 0) h.append("、");
                ReportData.SkippedSection s = data.skipped.get(i);
                h.append(esc(s.title)).append("（").append(esc(s.reason)).append("）");
            }
            h.append("</span>\n");
        }
        h.append("</div>\n</div>\n");

        // summary cards
        ReportData.Summary sum = data.summary == null ? new ReportData.Summary() : data.summary;
        h.append("<div class=\"cards\">\n");
        card(h, "主机总数", String.valueOf(sum.total));
        cardHtml(h, "在线 / 离线", sum.online + " <small>/ " + sum.offline + "</small>");
        cardHtml(h, "CPU 均值 / 峰值", f1(sum.cpuAvg) + "<small>% / " + f1(sum.cpuMax) + "%</small>");
        cardHtml(h, "内存 均值 / 峰值", f1(sum.memAvg) + "<small>% / " + f1(sum.memMax) + "%</small>");
        cardHtml(h, "磁盘 均值 / 峰值", f1(sum.diskAvg) + "<small>% / " + f1(sum.diskMax) + "%</small>");
        h.append("</div>\n");

        // conclusion
        if (data.conclusion != null) {
            ReportData.Conclusion c = data.conclusion;
            h.append("<div class=\"section\">\n<h2>巡检结论与健康评级</h2>\n");
            h.append("<p class=\"desc\">").append(esc(c.summary)).append("</p>\n<div class=\"cards\">\n");
            cardHtml(h, "整体评级", "<span class=\"badge badge-" + esc(c.ratingClass) + "\">" + esc(c.rating) + "</span>");
            card(h, "综合健康评分", f1(c.score));
            Map<String, Integer> sc = c.severityCounts == null ? Map.of() : c.severityCounts;
            cardHtml(h, "严重 / 警告 / 提示", sc.getOrDefault("critical", 0) + " <small>/ "
                    + sc.getOrDefault("warning", 0) + " / " + sc.getOrDefault("info", 0) + "</small>");
            card(h, "风险项总数", String.valueOf(c.totalFindings));
            h.append("</div>\n");
            if (c.topRisks != null && !c.topRisks.isEmpty()) {
                h.append("<h3 style=\"font-size:14px;margin:16px 0 8px;\">Top 风险清单</h3>\n")
                        .append("<ul style=\"margin:0;padding-left:20px;font-size:13px;\">\n");
                for (String risk : c.topRisks) {
                    h.append("<li>").append(esc(risk)).append("</li>");
                }
                h.append("</ul>\n");
            }
            h.append("</div>\n");
        }

        // comparison
        if (data.comparison != null) {
            ReportData.Comparison cp = data.comparison;
            h.append("<div class=\"section\">\n<h2>环比对比（与上一周期）</h2>\n")
                    .append("<p class=\"desc\">对比上一等长周期的关键指标，变化 = 本期 − 上期；绿色为改善、红色为恶化。</p>\n")
                    .append("<table>\n<thead><tr><th>指标</th><th>本期</th><th>上期</th><th>变化</th></tr></thead>\n<tbody>\n");
            cmpRow(h, "主机在线率", cp.onlineRate, cp.prevOnlineRate, true, true);
            cmpRow(h, "CPU 均值", cp.cpuAvg, cp.prevCpuAvg, false, true);
            cmpRow(h, "内存 均值", cp.memAvg, cp.prevMemAvg, false, true);
            cmpRow(h, "磁盘 峰值", cp.diskMax, cp.prevDiskMax, false, true);
            cmpRow(h, "综合健康评分", cp.healthScore, cp.prevHealthScore, true, false);
            h.append("</tbody>\n</table>\n</div>\n");
        }

        // charts
        if (data.charts != null && !data.charts.isEmpty()) {
            h.append("<div class=\"section\">\n<h2>资源趋势与健康概览</h2>\n")
                    .append("<p class=\"desc\">柱状图用于横向对比各主机资源水位与健康状态分布；折线图展示单节点 CPU、内存、磁盘使用率随时间的变化趋势。</p>\n")
                    .append("<div class=\"chart-grid\">\n");
            for (ReportData.ChartItem ch : data.charts) {
                h.append("<div class=\"chart-card\">\n")
                        .append("<div style=\"font-size:13px;font-weight:600;color:#1f2d3d;padding:2px 4px 6px;\">")
                        .append(esc(ch.title)).append("</div>\n")
                        .append(ch.svg == null ? "" : ch.svg).append("\n</div>\n");
            }
            h.append("</div>\n</div>\n");
        }

        // nodes
        if (data.nodes != null && !data.nodes.isEmpty()) {
            h.append("<div class=\"section\">\n<h2>主机巡检明细</h2>\n")
                    .append("<p class=\"desc\">覆盖 CPU、内存、磁盘使用率峰值与系统负载，并给出综合健康评分（满分 100）。</p>\n")
                    .append("<table>\n<thead>\n<tr><th>主机</th><th>IP</th><th>分组</th><th>状态</th><th>健康</th><th>评分</th>")
                    .append("<th>CPU 均值/峰值</th><th>内存 均值/峰值</th><th>磁盘 均值/峰值</th><th>负载</th><th>最后上报</th></tr>\n")
                    .append("</thead>\n<tbody>\n");
            for (ReportData.NodeStat n : data.nodes) {
                h.append("<tr>")
                        .append("<td>").append(esc(n.name)).append("</td>")
                        .append("<td class=\"muted\">").append(esc(n.ip)).append("</td>")
                        .append("<td class=\"muted\">").append(n.group == null || n.group.isEmpty() ? "—" : esc(n.group)).append("</td>")
                        .append("<td>").append("online".equals(n.status)
                                ? "<span class=\"badge badge-healthy\">在线</span>"
                                : "<span class=\"badge badge-offline\">离线</span>").append("</td>")
                        .append("<td><span class=\"badge badge-").append(esc(n.health)).append("\">")
                        .append(statusLabel(n.health)).append("</span></td>")
                        .append("<td><b>").append(f1(n.healthScore)).append("</b></td>")
                        .append("<td>").append(f1(n.cpuAvg)).append("% / ").append(f1(n.cpuMax)).append("%</td>")
                        .append("<td>").append(f1(n.memAvg)).append("% / ").append(f1(n.memMax)).append("%</td>")
                        .append("<td>").append(f1(n.diskAvg)).append("% / ").append(f1(n.diskMax)).append("%</td>")
                        .append("<td>").append(f1(n.loadAvg)).append("</td>")
                        .append("<td class=\"muted\">").append(fmtTime(n.lastSeen)).append("</td>")
                        .append("</tr>\n");
            }
            h.append("</tbody>\n</table>\n</div>\n");

            // deep dive
            h.append("<div class=\"section\">\n<h2>主机网络、磁盘 IO 与进程深化</h2>\n")
                    .append("<p class=\"desc\">网络流量与磁盘 IO 取各主机最新采样；分区按使用率降序列出 Top；Top 进程为最近一次上报的实时快照（非历史均值）。</p>\n");
            for (ReportData.NodeStat n : data.nodes) {
                boolean hasNet = n.netIfaces != null && !n.netIfaces.isEmpty();
                boolean hasIo = n.diskIO != null && !n.diskIO.isEmpty();
                boolean hasPart = n.partitions != null && !n.partitions.isEmpty();
                boolean hasProc = n.processes != null && !n.processes.isEmpty();
                if (!hasNet && !hasIo && !hasPart && !hasProc) {
                    continue;
                }
                h.append("<div style=\"border:1px solid var(--line);border-radius:10px;padding:12px 14px;margin-bottom:14px;\">\n")
                        .append("<div style=\"font-weight:700;margin-bottom:8px;\">").append(esc(n.name))
                        .append(" <span class=\"muted\" style=\"font-weight:400;\">（").append(esc(n.ip)).append("）</span></div>\n");
                if (hasNet) {
                    h.append("<div style=\"font-size:12.5px;color:var(--dim);margin:6px 0 2px;\">网络流量（最新）</div>\n")
                            .append("<table><thead><tr><th>网卡</th><th>接收 (MB/s)</th><th>发送 (MB/s)</th><th>丢包 (pkt/s)</th></tr></thead><tbody>\n");
                    for (ReportData.NetIfaceStat s : n.netIfaces) {
                        h.append("<tr><td>").append(esc(s.name)).append("</td><td>").append(f1(s.recvMBps))
                                .append("</td><td>").append(f1(s.sentMBps)).append("</td><td>")
                                .append(f1(s.dropPps)).append("</td></tr>");
                    }
                    h.append("\n</tbody></table>\n");
                }
                if (hasIo) {
                    h.append("<div style=\"font-size:12.5px;color:var(--dim);margin:6px 0 2px;\">磁盘 IO（最新）</div>\n")
                            .append("<table><thead><tr><th>设备</th><th>读 (MB/s)</th><th>写 (MB/s)</th><th>读 IOPS</th><th>写 IOPS</th></tr></thead><tbody>\n");
                    for (ReportData.DiskIOStat s : n.diskIO) {
                        h.append("<tr><td>").append(esc(s.device)).append("</td><td>").append(f1(s.readMBps))
                                .append("</td><td>").append(f1(s.writeMBps)).append("</td><td>")
                                .append(f1(s.readIOPS)).append("</td><td>").append(f1(s.writeIOPS)).append("</td></tr>");
                    }
                    h.append("\n</tbody></table>\n");
                }
                if (hasPart) {
                    h.append("<div style=\"font-size:12.5px;color:var(--dim);margin:6px 0 2px;\">磁盘分区（按使用率降序）</div>\n")
                            .append("<table><thead><tr><th>挂载点</th><th>设备</th><th>类型</th><th>使用率</th><th>已用</th><th>总量</th></tr></thead><tbody>\n");
                    for (ReportData.DiskPartStat s : n.partitions) {
                        h.append("<tr><td>").append(esc(s.mount)).append("</td><td class=\"muted\">").append(esc(s.device))
                                .append("</td><td class=\"muted\">").append(esc(s.fstype)).append("</td><td>")
                                .append(f1(s.usedPct)).append("%</td><td>").append(f1(s.usedGB)).append(" GB</td><td>")
                                .append(f1(s.totalGB)).append(" GB</td></tr>");
                    }
                    h.append("\n</tbody></table>\n");
                }
                if (hasProc) {
                    h.append("<div style=\"font-size:12.5px;color:var(--dim);margin:6px 0 2px;\">Top 进程（实时快照）</div>\n")
                            .append("<table><thead><tr><th>PID</th><th>进程</th><th>CPU%</th><th>内存%</th></tr></thead><tbody>\n");
                    for (ReportData.ProcStat s : n.processes) {
                        h.append("<tr><td class=\"muted\">").append(s.pid).append("</td><td>").append(esc(s.name))
                                .append("</td><td>").append(f1(s.cpuPct)).append("</td><td>").append(f1(s.memPct)).append("</td></tr>");
                    }
                    h.append("\n</tbody></table>\n");
                }
                h.append("</div>\n");
            }
            h.append("</div>\n");
        }

        // middleware
        if (data.middleware != null && !data.middleware.isEmpty()) {
            h.append("<div class=\"section\">\n<h2>中间件监控明细</h2>\n")
                    .append("<p class=\"desc\">补充连接数、响应时间、内存使用率、命中率等关键指标。响应时间：Redis 取自命令平均时延，MySQL/PostgreSQL 取自在库平均语句时延（分别来自 performance_schema 与 pg_stat_statements，未启用相关统计时显示「—」）。已覆盖 Redis、MySQL、PostgreSQL、Nginx，以及 Kafka、RocketMQ、MongoDB、Kubernetes、Docker 等中间件类型。</p>\n")
                    .append("<table>\n<thead>\n<tr><th>类型</th><th>实例</th><th>节点</th><th>角色/拓扑</th><th>状态</th>")
                    .append("<th>连接数</th><th>响应时间</th><th>内存使用率</th><th>命中率</th><th>吞吐</th><th>连接数趋势</th><th>备注</th></tr>\n")
                    .append("</thead>\n<tbody>\n");
            for (ReportData.MwInstance m : data.middleware) {
                h.append("<tr>")
                        .append("<td><span class=\"tag\">").append(esc(m.type)).append("</span></td>")
                        .append("<td>").append(esc(m.instance)).append("</td>")
                        .append("<td class=\"muted\">").append(esc(m.node)).append("</td>")
                        .append("<td class=\"muted\">")
                        .append(m.role == null ? "" : esc(m.role))
                        .append(m.topology == null || m.topology.isEmpty() ? "" : " / " + esc(m.topology))
                        .append("</td>")
                        .append("<td>");
                if (m.up) {
                    h.append("<span class=\"badge badge-").append(esc(m.status)).append("\">")
                            .append(statusLabel(m.status)).append("</span>");
                } else {
                    h.append("<span class=\"badge badge-offline\">离线</span>");
                }
                h.append("</td>")
                        .append("<td>").append(f1(m.connUsed));
                if (m.connMax != 0) {
                    h.append(" <span class=\"muted\">/ ").append(f1(m.connMax))
                            .append(" (").append(f1(m.connPct)).append("%)</span>");
                }
                h.append("</td>")
                        .append("<td>").append(m.respTime != 0 ? f1(m.respTime) + " ms" : "—").append("</td>")
                        .append("<td>").append(m.memPct != 0 ? f1(m.memPct) + "%" : "—").append("</td>")
                        .append("<td>").append(m.hitRate != 0 ? f1(m.hitRate) + "%" : "—").append("</td>")
                        .append("<td>").append(m.throughput != 0 ? f1(m.throughput) : "—").append("</td>")
                        .append("<td>").append(m.trend == null || m.trend.isEmpty() ? ""
                                : ReportCharts.sparkline(m.trend, "#409eff", 120, 34)).append("</td>")
                        .append("<td class=\"muted\">").append(m.extra == null || m.extra.isEmpty() ? "—" : esc(m.extra)).append("</td>")
                        .append("</tr>\n");
            }
            h.append("</tbody>\n</table>\n</div>\n");
        }

        // assets
        if (data.assets != null) {
            ReportData.AssetsSection a = data.assets;
            h.append("<div class=\"section\">\n<h2>资产与配置</h2>\n")
                    .append("<p class=\"desc\">台账健康度、近 ").append(a.changeWindowDays)
                    .append(" 天变更字段数、关系总览与最近一次配置巡检的结论。只给聚合计数，不含属性值与差异明细（要看明细请去「资产与配置」页）。</p>\n")
                    .append("<div class=\"cards\">\n");
            card(h, "资产总数", String.valueOf(a.total));
            card(h, "失联", String.valueOf(a.missing));
            card(h, "无责任人", String.valueOf(a.noOwner));
            card(h, "人工 / 采集冲突", String.valueOf(a.conflict));
            card(h, "已忽略", String.valueOf(a.ignored));
            card(h, "近 " + a.changeWindowDays + " 天变更字段", String.valueOf(a.changes));
            h.append("</div>\n<h3 style=\"font-size:14px;margin:16px 0 8px;\">关系总览</h3>\n")
                    .append("<p class=\"desc\">共 ").append(a.linksTotal).append(" 条关系；")
                    .append(a.noLinkAssets).append(" 个资产没有任何关系（纳管了却没接线，是台账质量的信号）。</p>\n");
            if (a.linkGroups != null && !a.linkGroups.isEmpty()) {
                h.append("<table><thead><tr><th>来源类型</th><th>关系</th><th>目标类型</th><th>边来源</th><th>条数</th></tr></thead><tbody>\n");
                for (ReportData.AssetLinkGroup g : a.linkGroups) {
                    h.append("<tr><td>").append(esc(g.fromType)).append("</td><td>").append(esc(g.kind))
                            .append("</td><td>").append(esc(g.toType)).append("</td><td class=\"muted\">")
                            .append(esc(g.source)).append("</td><td>").append(g.count).append("</td></tr>");
                }
                h.append("\n</tbody></table>\n");
            }
            if (a.inspect != null) {
                ReportData.AssetInspectInfo ins = a.inspect;
                h.append("<h3 style=\"font-size:14px;margin:16px 0 8px;\">最近一次配置巡检</h3>\n<div class=\"cards\">\n");
                card(h, "巡检资产数", String.valueOf(ins.assets));
                card(h, "差异项", String.valueOf(ins.findings));
                card(h, "首次建基线", String.valueOf(ins.baselined));
                cardHtml(h, "执行时间", "<span style=\"font-size:13px;\">" + fmtTime(ins.at) + "</span>");
                h.append("</div>\n");
                if (ins.truncated) {
                    h.append("<p class=\"desc\">本次巡检因资产数超过单次上限而只覆盖了前一部分，计数不是全量。</p>\n");
                }
                if (ins.byLevel != null && !ins.byLevel.isEmpty()) {
                    h.append("<table><thead><tr><th>差异级别</th><th>条数</th></tr></thead><tbody>\n");
                    for (Map.Entry<String, Integer> e : ins.byLevel.entrySet()) {
                        h.append("<tr><td>").append(esc(e.getKey())).append("</td><td>").append(e.getValue()).append("</td></tr>");
                    }
                    h.append("\n</tbody></table>\n<p class=\"desc\">分级计数按前 ").append(ins.sampled)
                            .append(" 条差异项统计（有读取上限），与上方差异项总数不等时属正常。</p>\n");
                }
            }
            h.append("</div>\n");
        }

        // container
        if (data.container != null) {
            ReportData.ContainerSection c = data.container;
            h.append("<div class=\"section\">\n<h2>容器与工作负载</h2>\n")
                    .append("<p class=\"desc\">").append(esc(c.snapshotNote)).append("</p>\n<div class=\"cards\">\n");
            cardHtml(h, "集群（在线 / 总数）", c.clustersUp + " <small>/ " + c.clustersTotal + "</small>");
            cardHtml(h, "节点（就绪 / 总数）", c.nodesReady + " <small>/ " + c.nodesTotal + "</small>");
            cardHtml(h, "Pod（运行 / 总数）", c.podsRunning + " <small>/ " + c.podsTotal + "</small>");
            card(h, "Pod 异常", String.valueOf(c.podsAbnormal));
            cardHtml(h, "Pending / Failed", c.podsPending + " <small>/ " + c.podsFailed + "</small>");
            h.append("</div>\n");
            if (c.workloads != null && !c.workloads.isEmpty()) {
                h.append("<table><thead><tr><th>工作负载</th><th>总数</th><th>不健康</th></tr></thead><tbody>\n");
                for (ReportData.ContainerWorkloadStat w : c.workloads) {
                    h.append("<tr><td>").append(esc(w.kind)).append("</td><td>").append(w.total)
                            .append("</td><td>").append(w.unhealthy).append("</td></tr>");
                }
                h.append("\n</tbody></table>\n");
            }
            if (c.assetCounts != null && !c.assetCounts.isEmpty()) {
                h.append("<p class=\"desc\">台账中的容器类资产：");
                for (Map.Entry<String, Integer> e : c.assetCounts.entrySet()) {
                    h.append(esc(e.getKey())).append(" ").append(e.getValue()).append(" 条；");
                }
                h.append("Pod 与工作负载是短命对象，默认不计入台账首页与健康度摘要。</p>\n");
            }
            h.append("<table><thead><tr><th>集群</th><th>节点</th><th>版本</th><th>分组</th><th>状态</th></tr></thead><tbody>\n");
            if (c.clusters != null) {
                for (ReportData.ContainerCluster cl : c.clusters) {
                    h.append("<tr><td>").append(esc(cl.name)).append("</td><td class=\"muted\">").append(esc(cl.node))
                            .append("</td><td class=\"muted\">").append(esc(cl.version)).append("</td><td class=\"muted\">")
                            .append(esc(cl.group)).append("</td><td>")
                            .append(cl.up ? "<span class=\"badge badge-healthy\">在线</span>"
                                    : "<span class=\"badge badge-offline\">离线</span>")
                            .append("</td></tr>");
                }
            }
            h.append("\n</tbody></table>\n</div>\n");
        }

        // logs
        if (data.logs != null) {
            ReportData.LogsSection l = data.logs;
            h.append("<div class=\"section\">\n<h2>日志</h2>\n")
                    .append("<p class=\"desc\">日志后端的自述能力与存储现状（由后端自己回答，不由平台按配置推断）。本章不含日志正文。</p>\n")
                    .append("<div class=\"cards\">\n");
            cardHtml(h, "后端", "<span style=\"font-size:14px;\">" + esc(l.backend) + "</span>");
            cardHtml(h, "全文索引 / 字段索引", "<span style=\"font-size:14px;\">"
                    + (l.fullTextIndex ? "有" : "无") + " / " + (l.fieldIndex ? "有" : "无") + "</span>");
            if (l.scanBudgetLines != 0) {
                cardHtml(h, "单次扫描预算", "<span style=\"font-size:14px;\">" + l.scanBudgetMb
                        + " MiB / " + l.scanBudgetLines + " 行</span>");
            }
            if (l.sources != 0) {
                cardHtml(h, "来源 / 节点", l.sources + " <small>/ " + l.nodes + "</small>");
            }
            if (l.newestDay != null && !l.newestDay.isEmpty()) {
                cardHtml(h, "数据跨度", "<span style=\"font-size:13px;\">" + esc(l.oldestDay)
                        + " ~ " + esc(l.newestDay) + "</span>");
            }
            h.append("</div>\n");
            if (l.storageNote != null && !l.storageNote.isEmpty()) {
                h.append("<p class=\"desc\">").append(esc(l.storageNote)).append("</p>\n");
            }
            if (l.probeError != null && !l.probeError.isEmpty()) {
                h.append("<p class=\"desc\">存储探测失败：").append(esc(l.probeError)).append("（这不代表没有日志）。</p>\n");
            }
            if (l.truncated) {
                h.append("<p class=\"desc\">存储探测触到条目上限，上面的规模是「至少这么多」。</p>\n");
            }
            if (l.notes != null && !l.notes.isEmpty()) {
                h.append("<ul style=\"margin:0;padding-left:20px;font-size:13px;\">");
                for (String note : l.notes) {
                    h.append("<li>").append(esc(note)).append("</li>");
                }
                h.append("</ul>\n");
            }
            h.append("</div>\n");
        }

        // security
        if (data.security != null && data.security.hasData) {
            ReportData.SecuritySection s = data.security;
            h.append("<div class=\"section\">\n<h2>安全中心巡检</h2>\n")
                    .append("<p class=\"desc\">汇总安全基线评分与巡检周期内检测到的安全事件。</p>\n<div class=\"cards\">\n");
            card(h, "基线评分均值", f1(s.avgScore));
            card(h, "低分节点数", String.valueOf(s.lowScoreNodes));
            cardHtml(h, "严重 / 警告事件", s.criticalEvents + " <small>/ " + s.warningEvents + "</small>");
            card(h, "CVE 相关", String.valueOf(s.cveCount));
            h.append("</div>\n");
            if (s.riskNodes != null && !s.riskNodes.isEmpty()) {
                h.append("<p style=\"margin:12px 0 4px;font-size:13px;font-weight:600;\">低分节点（评分 &lt; 70）：</p>\n")
                        .append("<p class=\"muted\" style=\"margin:0;\">");
                for (String node : s.riskNodes) {
                    h.append("<span class=\"tag\">").append(esc(node)).append("</span>");
                }
                h.append("</p>\n");
            }
            if (s.events != null && !s.events.isEmpty()) {
                h.append("<h3 style=\"font-size:14px;margin:16px 0 8px;\">安全事件（Top ")
                        .append(s.events.size()).append("）</h3>\n")
                        .append("<table><thead><tr><th>时间</th><th>节点</th><th>类别</th><th>级别</th><th>描述</th></tr></thead><tbody>\n");
                for (SecurityEvent e : s.events) {
                    h.append("<tr><td class=\"muted\">").append(fmtTime(e.timestamp)).append("</td><td>")
                            .append(esc(e.node)).append("</td><td>").append(esc(catLabel(e.category)))
                            .append("</td><td><span class=\"badge badge-sev-").append(sevClass(e.severity)).append("\">")
                            .append(sevLabel(e.severity)).append("</span></td><td>").append(esc(e.message)).append("</td></tr>\n");
                }
                h.append("</tbody></table>\n");
            }
            h.append("</div>\n");
        }

        // findings
        if (data.findings != null && !data.findings.isEmpty()) {
            h.append("<div class=\"section\">\n<h2>巡检发现与处置建议</h2>\n")
                    .append("<p class=\"desc\">按严重程度（严重 &gt; 警告）排序，每条发现均细化到具体问题描述、影响范围与修复建议。</p>\n")
                    .append("<div class=\"findings\">\n");
            for (ReportData.Finding f : data.findings) {
                h.append("<div class=\"finding ").append(esc(f.severity)).append("\">\n<div class=\"f-head\">\n")
                        .append("<span class=\"badge badge-sev-").append(esc(f.severity)).append("\">")
                        .append(sevLabel(f.severity)).append("</span>\n")
                        .append("<span class=\"f-title\">").append(esc(f.title)).append("</span>\n")
                        .append("<span class=\"tag\">").append(esc(f.category)).append("</span>\n")
                        .append("<span class=\"f-res\">对象：").append(esc(f.resource)).append("</span>\n</div>\n")
                        .append("<div class=\"f-body\">\n")
                        .append("<p><span class=\"lab\">问题描述：</span>").append(esc(f.detail)).append("</p>\n")
                        .append("<p><span class=\"lab\">影响范围：</span>").append(esc(f.impact)).append("</p>\n")
                        .append("<p><span class=\"lab\">修复建议：</span>").append(esc(f.suggestion)).append("</p>\n")
                        .append("</div>\n</div>\n");
            }
            h.append("</div>\n</div>\n");
        } else {
            h.append("<div class=\"section\"><p class=\"empty\">本周期未检测到明显风险项，各主机与中间件指标处于正常区间。</p></div>\n");
        }

        h.append("<div class=\"footer\">本报告由 yingzhao-monitor 自动生成 · 数据来源为时序监控库</div>\n")
                .append("</div>\n</body>\n</html>\n");
        return h.toString();
    }

    /** 输出统计卡片，值按纯文本转义。 */
    private static void card(StringBuilder h, String label, String value) {
        cardHtml(h, label, esc(value));
    }

    /** 输出统计卡片，值已是可信 HTML 片段（调用方负责其中文本转义）。 */
    private static void cardHtml(StringBuilder h, String label, String valueHtml) {
        h.append("<div class=\"stat\"><div class=\"k\">").append(esc(label)).append("</div><div class=\"v\">")
                .append(valueHtml).append("</div></div>\n");
    }

    /** 输出环比对比表格行；goodWhenUp 表示指标上升是好事，percent 决定是否带百分号。 */
    private static void cmpRow(StringBuilder h, String label, double cur, double prev,
                               boolean goodWhenUp, boolean percent) {
        h.append("<tr><td>").append(esc(label)).append("</td><td>").append(f1(cur));
        if (percent) h.append("%");
        h.append("</td><td>").append(f1(prev));
        if (percent) h.append("%");
        h.append("</td><td>").append(cmp(cur, prev, goodWhenUp));
        if (percent) h.append("%");
        h.append("</td></tr>\n");
    }

    /** 生成带方向箭头与颜色样式的环比变化片段。 */
    private static String cmp(double cur, double prev, boolean goodWhenUp) {
        double d = cur - prev;
        double abs = Math.abs(d);
        if (d > 0.0001) {
            return "<span class=\"cmp " + (goodWhenUp ? "good" : "bad") + "\">▲ " + f1(abs) + "</span>";
        }
        if (d < -0.0001) {
            return "<span class=\"cmp " + (goodWhenUp ? "bad" : "good") + "\">▼ " + f1(abs) + "</span>";
        }
        return "<span class=\"cmp flat\">—</span>";
    }

    /** 数值格式化：绝对值 ≥100 取整，否则保留一位小数。 */
    private static String f1(double v) {
        return Math.abs(v) >= 100
                ? String.format(Locale.ROOT, "%.0f", v)
                : String.format(Locale.ROOT, "%.1f", v);
    }

    /** 时间戳格式化为完整时间，0 返回短横线。 */
    private static String fmtTime(long ms) {
        if (ms == 0) {
            return "-";
        }
        return FULL_TIME.format(Instant.ofEpochMilli(ms));
    }

    /** 健康状态中文标签（已做 HTML 转义）。 */
    private static String statusLabel(String s) {
        if (s == null) return "";
        return switch (s) {
            case "healthy" -> "健康";
            case "warning" -> "关注";
            case "critical" -> "预警";
            case "offline" -> "离线";
            default -> esc(s);
        };
    }

    /** 风险级别中文标签（已做 HTML 转义）。 */
    private static String sevLabel(String s) {
        if (s == null) return "";
        return switch (s) {
            case "critical" -> "严重";
            case "warning" -> "警告";
            case "info" -> "提示";
            default -> esc(s);
        };
    }

    /** 风险级别对应的 CSS 样式后缀（critical/warning/info）。 */
    private static String sevClass(String s) {
        if ("critical".equals(s)) return "critical";
        if ("warning".equals(s)) return "warning";
        return "info";
    }

    /** 安全事件类别中文名，未知类别原样返回。 */
    private static String catLabel(String cat) {
        if (cat == null) return "";
        return switch (cat) {
            case "ssh_bruteforce" -> "SSH 暴力破解";
            case "ssh_audit" -> "SSH 登录审计";
            case "fim" -> "文件完整性";
            case "process_anomaly" -> "异常进程";
            case "sudo_audit" -> "sudo 审计";
            case "cat_ban" -> "fail2ban 封禁";
            default -> cat;
        };
    }

    /** HTML 转义五个特殊字符，防止报告内容注入标签或脚本。 */
    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
