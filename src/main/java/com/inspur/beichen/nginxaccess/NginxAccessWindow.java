package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.ingest.ReportPayload;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Nginx access log 地理聚合内存滑动窗口：
 * Agent 上报的 Top-N 来源 IP 经 IP 归属库映射为省份/国家，在窗口内聚合，
 * 供数据大屏 Nginx 分析板块展示；超过 TTL 整体重置（实时大屏场景，重启丢历史可接受）。
 */
public class NginxAccessWindow {

    /** 汇总中保留的 Top URI 数量。 */
    private static final int MAX_TOP_URIS = 10;
    /** 汇总中保留的 Top IP 数量。 */
    private static final int MAX_TOP_IPS = 50;

    /** 归属地查询器。 */
    private final Geo geo;
    /** 窗口过期时长（毫秒）。 */
    private final long ttlMs;
    /** 时钟源（便于测试控制时间）。 */
    private final LongSupplier clock;

    /** 地理来源点：key = scope|name（scope 为 cn/world）。 */
    private final Map<String, Point> points = new HashMap<>();
    /** 状态码 → 计数。 */
    private final Map<String, Double> statusCnt = new HashMap<>();
    /** URI → 计数。 */
    private final Map<String, Double> uris = new HashMap<>();
    /** 来源 IP → 聚合。 */
    private final Map<String, IPAgg> ips = new HashMap<>();
    /** 实例 key（node|instance 或 instance）→ 单实例聚合。 */
    private final Map<String, InstanceAgg> insts = new HashMap<>();
    /** 总请求数。 */
    private double totalRequests;
    /** 总响应字节数。 */
    private double totalBytes;
    /** 周期秒数累计（用于计算平均速率）。 */
    private double periodSecSum;
    /** 最近一次写入时间（毫秒）；0 表示尚未写入。 */
    private long lastAddAt;

    /** 名称与计数项。 */
    public static class NameCount {
        /** 名称。 */
        public String name;
        /** 计数。 */
        public double count;
    }

    /** 地理来源点聚合（省份或国家）。 */
    public static class Point {
        /** 省份简称 / 国家中文名。 */
        public String name;
        /** 国家英文名（世界地图 GeoJSON name 匹配用）。 */
        public String countryEn;
        /** 请求数。 */
        public double requests;
        /** 响应字节数。 */
        public double bytes;
    }

    /** 来源 IP 聚合（带归属地，用于 Top IP 排行）。 */
    public static class IPAgg {
        /** 客户端 IP。 */
        public String ip;
        /** 请求数。 */
        public double requests;
        /** 响应字节数。 */
        public double bytes;
        /** 国家中文名。 */
        public String country;
        /** 国家英文名。 */
        public String countryEn;
        /** 省份简称。 */
        public String province;
    }

    /** 单实例速率汇总。 */
    public static class InstanceRate {
        /** 请求数。 */
        public double requests;
        /** 响应字节数。 */
        public double bytes;
        /** 每秒请求数。 */
        public double rate;
    }

    /** 单个 Nginx 实例的访问分析汇总。 */
    public static class InstanceSummary {
        /** 总请求数。 */
        public double totalRequests;
        /** 总请求速率。 */
        public double totalRate;
        /** 总响应字节数。 */
        public double totalBytes;
        /** 状态码分布。 */
        public Map<String, Double> statusCounts = new LinkedHashMap<>();
        /** Top URI 列表。 */
        public List<NameCount> topUris = new ArrayList<>();
        /** Top IP 列表。 */
        public List<IPAgg> topIps = new ArrayList<>();
    }

    /** Nginx 访问汇总快照。 */
    public static class Summary {
        /** 总请求数。 */
        public double totalRequests;
        /** 总响应字节数。 */
        public double totalBytes;
        /** 总请求速率（每秒请求数）。 */
        public double totalRate;
        /** 状态码分布。 */
        public Map<String, Double> statusCounts = new LinkedHashMap<>();
        /** Top URI 列表。 */
        public List<NameCount> topUris = new ArrayList<>();
        /** Top IP 列表。 */
        public List<IPAgg> topIps = new ArrayList<>();
        /** 实例速率表，key=node|instance（node 为空时为 instance）。 */
        public Map<String, InstanceRate> instances = new LinkedHashMap<>();
        /** 实例汇总表，key=node|instance（node 为空时为 instance）。 */
        public Map<String, InstanceSummary> instanceSummaries = new LinkedHashMap<>();
    }

    /** 单实例周期聚合（内部可变结构）。 */
    private static class InstanceAgg {
        /** 请求数。 */
        double requests;
        /** 字节数。 */
        double bytes;
        /** 周期秒数累计。 */
        double periodSecSum;
        /** 状态码计数。 */
        final Map<String, Double> statusCnt = new HashMap<>();
        /** URI 计数。 */
        final Map<String, Double> uris = new HashMap<>();
        /** 来源 IP 聚合。 */
        final Map<String, IPAgg> ips = new HashMap<>();
        /** 地理来源点。 */
        final Map<String, Point> points = new HashMap<>();
    }

    /** 使用系统时钟创建窗口。 */
    public NginxAccessWindow(Geo geo, Duration ttl) {
        this(geo, ttl, System::currentTimeMillis);
    }

    /** 指定时钟源创建窗口。 */
    public NginxAccessWindow(Geo geo, Duration ttl, LongSupplier clock) {
        this.geo = geo;
        this.ttlMs = ttl == null ? Duration.ofHours(1).toMillis() : ttl.toMillis();
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 实例聚合 key：节点非空时为 node|instance，否则为 instance。 */
    static String accessInstanceKey(ReportPayload.NginxAccessStat st) {
        String instance = st.instance == null ? "" : st.instance;
        if (st.node != null && !st.node.isEmpty()) {
            return st.node + "|" + instance;
        }
        return instance;
    }

    /** 接收一批上报的 access log 聚合统计。 */
    public synchronized void add(List<ReportPayload.NginxAccessStat> stats) {
        if (stats == null || stats.isEmpty()) {
            return;
        }
        long now = clock.getAsLong();
        if (lastAddAt == 0) {
            lastAddAt = now;
        }
        // 滑动窗口：超过 TTL 整体重置
        if (now - lastAddAt > ttlMs) {
            reset();
            lastAddAt = now;
        }
        for (ReportPayload.NginxAccessStat st : stats) {
            if (st == null) {
                continue;
            }
            String key = accessInstanceKey(st);
            InstanceAgg ia = insts.computeIfAbsent(key, k -> new InstanceAgg());
            ia.requests += st.requests;
            ia.bytes += st.bytes;
            ia.periodSecSum += st.periodSec;

            totalRequests += st.requests;
            totalBytes += st.bytes;
            periodSecSum += st.periodSec;

            if (st.statusCount != null) {
                for (Map.Entry<String, Double> e : st.statusCount.entrySet()) {
                    double cnt = e.getValue() == null ? 0 : e.getValue();
                    String code = e.getKey() == null ? "" : e.getKey();
                    statusCnt.merge(code, cnt, Double::sum);
                    ia.statusCnt.merge(code, cnt, Double::sum);
                }
            }
            if (st.topUris != null) {
                for (ReportPayload.NameCount u : st.topUris) {
                    if (u == null) {
                        continue;
                    }
                    String name = u.name == null ? "" : u.name;
                    uris.merge(name, u.count, Double::sum);
                    ia.uris.merge(name, u.count, Double::sum);
                }
            }
            if (st.topIps != null) {
                for (ReportPayload.IPCount ip : st.topIps) {
                    if (ip == null) {
                        continue;
                    }
                    String addr = ip.ip == null ? "" : ip.ip;
                    IPAgg agg = ips.computeIfAbsent(addr, a -> {
                        Geo.Location loc = geo == null ? Geo.Location.EMPTY : geo.search(a);
                        IPAgg p = new IPAgg();
                        p.ip = a;
                        p.country = loc.country();
                        p.countryEn = loc.countryEn();
                        p.province = loc.province();
                        return p;
                    });
                    IPAgg instAgg = ia.ips.computeIfAbsent(addr, a -> {
                        IPAgg p = new IPAgg();
                        p.ip = a;
                        p.country = agg.country;
                        p.countryEn = agg.countryEn;
                        p.province = agg.province;
                        return p;
                    });
                    agg.requests += ip.requests;
                    agg.bytes += ip.bytes;
                    instAgg.requests += ip.requests;
                    instAgg.bytes += ip.bytes;
                    // 仅国内 IP（国家=中国）才计入中国省份地图，
                    // 避免外国 IP 把城市名误当作省份聚合进来。
                    if ("中国".equals(agg.country) && agg.province != null && !agg.province.isEmpty()) {
                        Point p = instancePoint(points, "cn|" + agg.province, "");
                        p.requests += ip.requests;
                        p.bytes += ip.bytes;
                        Point ip2 = instancePoint(ia.points, "cn|" + agg.province, "");
                        ip2.requests += ip.requests;
                        ip2.bytes += ip.bytes;
                    }
                    if (agg.country != null && !agg.country.isEmpty()) {
                        Point p = instancePoint(points, "world|" + agg.country, agg.countryEn);
                        p.requests += ip.requests;
                        p.bytes += ip.bytes;
                        Point ip2 = instancePoint(ia.points, "world|" + agg.country, agg.countryEn);
                        ip2.requests += ip.requests;
                        ip2.bytes += ip.bytes;
                    }
                }
            }
        }
    }

    /** 获取或创建地理点；countryEn 仅在创建时生效。 */
    private static Point instancePoint(Map<String, Point> map, String key, String countryEn) {
        return map.computeIfAbsent(key, k -> {
            Point p = new Point();
            int idx = k.indexOf('|');
            p.name = idx >= 0 ? k.substring(idx + 1) : k;
            p.countryEn = countryEn == null ? "" : countryEn;
            return p;
        });
    }

    /** 清空窗口数据。 */
    private void reset() {
        points.clear();
        statusCnt.clear();
        uris.clear();
        ips.clear();
        insts.clear();
        totalRequests = 0;
        totalBytes = 0;
        periodSecSum = 0;
    }

    /** 返回指定 scope（cn|world）的来源点，按请求数降序。 */
    public synchronized List<Point> pointsFor(String scope, String instance) {
        Map<String, Point> source = points;
        if (instance != null && !instance.isEmpty()) {
            InstanceAgg ia = insts.get(instance);
            if (ia == null) {
                return new ArrayList<>();
            }
            source = ia.points;
        }
        String prefix = (scope == null ? "" : scope) + "|";
        List<Point> out = new ArrayList<>();
        for (Map.Entry<String, Point> e : source.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                Point src = e.getValue();
                Point copy = new Point();
                copy.name = src.name;
                copy.countryEn = src.countryEn;
                copy.requests = src.requests;
                copy.bytes = src.bytes;
                out.add(copy);
            }
        }
        out.sort(Comparator.comparingDouble((Point p) -> p.requests).reversed()
                .thenComparing(p -> p.name == null ? "" : p.name));
        return out;
    }

    /** 汇总单个实例的访问数据。 */
    private static InstanceSummary summarizeInstance(InstanceAgg ia) {
        InstanceSummary s = new InstanceSummary();
        if (ia == null) {
            return s;
        }
        s.totalRequests = ia.requests;
        s.totalBytes = ia.bytes;
        if (ia.periodSecSum > 0) {
            s.totalRate = round2(ia.requests / ia.periodSecSum);
        }
        s.statusCounts = new LinkedHashMap<>(ia.statusCnt);
        for (Map.Entry<String, Double> e : ia.uris.entrySet()) {
            NameCount nc = new NameCount();
            nc.name = e.getKey();
            nc.count = e.getValue();
            s.topUris.add(nc);
        }
        s.topUris.sort(Comparator.comparingDouble((NameCount n) -> n.count).reversed()
                .thenComparing(n -> n.name == null ? "" : n.name));
        if (s.topUris.size() > MAX_TOP_URIS) {
            s.topUris = new ArrayList<>(s.topUris.subList(0, MAX_TOP_URIS));
        }
        for (IPAgg ip : ia.ips.values()) {
            s.topIps.add(copyIp(ip));
        }
        s.topIps.sort(Comparator.comparingDouble((IPAgg p) -> p.requests).reversed()
                .thenComparing(p -> p.ip == null ? "" : p.ip));
        if (s.topIps.size() > MAX_TOP_IPS) {
            s.topIps = new ArrayList<>(s.topIps.subList(0, MAX_TOP_IPS));
        }
        return s;
    }

    /** 返回访问汇总快照（深拷贝，避免调用方修改窗口内部状态）。 */
    public synchronized Summary summary() {
        Summary s = new Summary();
        s.totalRequests = totalRequests;
        s.totalBytes = totalBytes;
        // 总速率为各实例速率之和（同一实例多次上报按累计请求/累计周期计算）
        double totalRate = 0;
        for (InstanceAgg ia : insts.values()) {
            if (ia.periodSecSum > 0) {
                totalRate += ia.requests / ia.periodSecSum;
            }
        }
        s.totalRate = round2(totalRate);
        s.statusCounts = new LinkedHashMap<>(statusCnt);
        for (Map.Entry<String, Double> e : uris.entrySet()) {
            NameCount nc = new NameCount();
            nc.name = e.getKey();
            nc.count = e.getValue();
            s.topUris.add(nc);
        }
        s.topUris.sort(Comparator.comparingDouble((NameCount n) -> n.count).reversed()
                .thenComparing(n -> n.name == null ? "" : n.name));
        if (s.topUris.size() > MAX_TOP_URIS) {
            s.topUris = new ArrayList<>(s.topUris.subList(0, MAX_TOP_URIS));
        }
        for (IPAgg ip : ips.values()) {
            s.topIps.add(copyIp(ip));
        }
        s.topIps.sort(Comparator.comparingDouble((IPAgg p) -> p.requests).reversed()
                .thenComparing(p -> p.ip == null ? "" : p.ip));
        if (s.topIps.size() > MAX_TOP_IPS) {
            s.topIps = new ArrayList<>(s.topIps.subList(0, MAX_TOP_IPS));
        }
        for (Map.Entry<String, InstanceAgg> e : insts.entrySet()) {
            InstanceAgg ia = e.getValue();
            double rate = 0;
            if (ia.periodSecSum > 0) {
                rate = ia.requests / ia.periodSecSum;
            }
            InstanceRate ir = new InstanceRate();
            ir.requests = ia.requests;
            ir.bytes = ia.bytes;
            ir.rate = round2(rate);
            s.instances.put(e.getKey(), ir);
            s.instanceSummaries.put(e.getKey(), summarizeInstance(ia));
        }
        return s;
    }

    /** 拷贝来源 IP 聚合，避免外部修改内部缓存。 */
    private static IPAgg copyIp(IPAgg src) {
        IPAgg p = new IPAgg();
        p.ip = src.ip;
        p.requests = src.requests;
        p.bytes = src.bytes;
        p.country = src.country;
        p.countryEn = src.countryEn;
        p.province = src.province;
        return p;
    }

    /** 保留两位小数（与 Go 版 int(v*100+0.5)/100 口径一致）。 */
    static double round2(double v) {
        return Math.floor(v * 100 + 0.5) / 100.0;
    }
}
