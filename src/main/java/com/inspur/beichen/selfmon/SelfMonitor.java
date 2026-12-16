package com.inspur.beichen.selfmon;

import com.inspur.beichen.ingest.Metric;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Server 自监控收集器：统计 HTTP 请求、时序库读写、通知发送、WebSocket 连接、
 * 告警评估与节点在线情况，并生成 {@code /api/v1/self/status} 快照与 {@code self_*} 指标。
 *
 * <p>与 Go 版 {@code internal/server/selfmon} 口径一致：同一份快照同时供状态接口、
 * 健康探针与周期指标上报使用，避免多处各算一套。所有计数使用原子量，可并发调用；
 * 告警与节点统计通过拉取式回调获取，避免反向依赖业务模块。</p>
 */
public class SelfMonitor {

    /** 自监控指标名前缀。 */
    public static final String METRIC_PREFIX = "self_";
    /** 取不到主机名时的节点标签兜底。 */
    public static final String DEFAULT_NODE_LABEL = "monitor-server";

    /** 服务版本号。 */
    private final String version;
    /** 自监控指标节点标签（默认主机名）。 */
    private final String node;
    /** 进程启动时间（毫秒时间戳）。 */
    private final long startedAt;
    /** 时钟源（毫秒时间戳）。 */
    private final LongSupplier clock;

    /** HTTP 请求总数。 */
    private final AtomicLong httpRequests = new AtomicLong();
    /** HTTP 错误（状态码 >= 400）数。 */
    private final AtomicLong httpErrors = new AtomicLong();
    /** 时序库写入总数。 */
    private final AtomicLong writeTotal = new AtomicLong();
    /** 时序库写入失败数。 */
    private final AtomicLong writeErrors = new AtomicLong();
    /** 时序库查询总数。 */
    private final AtomicLong queryTotal = new AtomicLong();
    /** 时序库查询失败数。 */
    private final AtomicLong queryErrors = new AtomicLong();
    /** 告警评估轮次总数。 */
    private final AtomicLong evalTotal = new AtomicLong();
    /** 最近一次评估完成的 Unix 秒；0 表示从未评估。 */
    private final AtomicLong evalLast = new AtomicLong();

    /** 告警评估周期（秒）；0 表示未启用告警。 */
    private volatile long evalIntervalSeconds;
    /** WebSocket 当前连接数读取函数。 */
    private volatile IntSupplier wsConnections;
    /** 告警活跃统计读取函数：返回 [firing, suppressed]。 */
    private volatile Supplier<int[]> alertStats;
    /** 节点统计读取函数：返回 [online, total]。 */
    private volatile Supplier<int[]> nodeStats;

    /** 通知计数保护锁。 */
    private final Object notifyLock = new Object();
    /** 渠道 -> 发送成功数。 */
    private final Map<String, Long> notifySent = new LinkedHashMap<>();
    /** 渠道 -> 发送失败数。 */
    private final Map<String, Long> notifyFailed = new LinkedHashMap<>();

    /** 使用系统时钟与主机名创建收集器。 */
    public SelfMonitor(String version) {
        this(version, defaultNodeLabel(), System::currentTimeMillis);
    }

    /**
     * 指定版本、节点标签与时钟源创建收集器（测试用）。
     *
     * @param version 服务版本号
     * @param node    节点标签，空值时回退 {@link #DEFAULT_NODE_LABEL}
     * @param clock   毫秒时钟
     */
    public SelfMonitor(String version, String node, LongSupplier clock) {
        this.version = version == null ? "" : version;
        this.node = node == null || node.isBlank() ? DEFAULT_NODE_LABEL : node;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.startedAt = this.clock.getAsLong();
    }

    /** 读取本机主机名，失败时回退默认节点标签。 */
    private static String defaultNodeLabel() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            return host == null || host.isBlank() ? DEFAULT_NODE_LABEL : host;
        } catch (Exception e) {
            return DEFAULT_NODE_LABEL;
        }
    }

    /** 返回服务版本号。 */
    public String version() {
        return version;
    }

    /** 返回自监控指标节点标签。 */
    public String node() {
        return node;
    }

    /** 返回进程启动时间（毫秒时间戳）。 */
    public long startedAt() {
        return startedAt;
    }

    /** 注入 WebSocket 连接数读取函数。 */
    public void setWsConnections(IntSupplier supplier) {
        this.wsConnections = supplier;
    }

    /** 注入告警统计读取函数：返回 [firing, suppressed]。 */
    public void setAlertStats(Supplier<int[]> supplier) {
        this.alertStats = supplier;
    }

    /** 注入节点统计读取函数：返回 [online, total]。 */
    public void setNodeStats(Supplier<int[]> supplier) {
        this.nodeStats = supplier;
    }

    /** 注入告警评估周期（秒），供 /readyz 判断评估循环是否停摆。 */
    public void setEvalIntervalSeconds(long seconds) {
        this.evalIntervalSeconds = Math.max(0, seconds);
    }

    /** 返回告警评估周期（秒）。 */
    public long evalIntervalSeconds() {
        return evalIntervalSeconds;
    }

    /** 记录一次 HTTP 请求；状态码 >= 400 计入错误数。 */
    public void addHttpRequest(int status) {
        httpRequests.incrementAndGet();
        if (status >= 400) {
            httpErrors.incrementAndGet();
        }
    }

    /** 记录一次时序库写入及其结果。 */
    public void addWrite(Throwable error) {
        writeTotal.incrementAndGet();
        if (error != null) {
            writeErrors.incrementAndGet();
        }
    }

    /** 记录一次时序库查询及其结果。 */
    public void addQuery(Throwable error) {
        queryTotal.incrementAndGet();
        if (error != null) {
            queryErrors.incrementAndGet();
        }
    }

    /** 记录一次通知发送，按渠道分别统计；空渠道记为 unknown。 */
    public void addNotify(String channel, Throwable error) {
        String ch = channel == null || channel.isBlank() ? "unknown" : channel;
        synchronized (notifyLock) {
            if (error != null) {
                notifyFailed.merge(ch, 1L, Long::sum);
            } else {
                notifySent.merge(ch, 1L, Long::sum);
            }
        }
    }

    /** 记录一轮告警评估完成。 */
    public void addEval() {
        evalTotal.incrementAndGet();
        evalLast.set(clock.getAsLong() / 1000L);
    }

    /** HTTP 请求统计。 */
    public static class HttpStats {
        /** 请求总数。 */
        public long requests;
        /** 错误数。 */
        public long errors;
    }

    /** 时序库读写统计。 */
    public static class TsdbStats {
        /** 写入总数。 */
        public long writeTotal;
        /** 写入失败数。 */
        public long writeErrors;
        /** 查询总数。 */
        public long queryTotal;
        /** 查询失败数。 */
        public long queryErrors;
    }

    /** 单渠道通知统计。 */
    public static class ChannelStats {
        /** 成功数。 */
        public long sent;
        /** 失败数。 */
        public long failed;
    }

    /** 通知统计。 */
    public static class NotifyStats {
        /** 发送成功总数。 */
        public long sent;
        /** 发送失败总数。 */
        public long failed;
        /** 按渠道统计。 */
        public Map<String, ChannelStats> byChannel = new LinkedHashMap<>();
    }

    /** 告警引擎统计。 */
    public static class AlertStats {
        /** 已完成评估轮次。 */
        public long evalTotal;
        /** 距上次评估完成的秒数；-1 表示尚未完成首次评估。 */
        public long evalAgeSeconds;
        /** 评估周期（秒）。 */
        public long evalIntervalSeconds;
        /** 活跃 firing 数。 */
        public int firing;
        /** 其中被抑制的数量。 */
        public int suppressed;
    }

    /** 节点在线统计。 */
    public static class NodeStats {
        /** 在线节点数。 */
        public int online;
        /** 节点总数。 */
        public int total;
    }

    /** 自监控快照（字段与 Go 版 Snapshot JSON 对齐）。 */
    public static class Snapshot {
        /** 服务版本。 */
        public String version;
        /** 节点标签。 */
        public String node;
        /** 启动时间（毫秒时间戳）。 */
        public long startedAt;
        /** 已运行秒数。 */
        public long uptimeSeconds;
        /** 采集时间（毫秒时间戳）。 */
        public long collectedAt;
        /** 线程数。 */
        public int goroutines;
        /** 已分配堆内存字节数。 */
        public long heapAllocBytes;
        /** GC 总次数。 */
        public long gcCount;
        /** HTTP 统计。 */
        public HttpStats http = new HttpStats();
        /** 时序库统计。 */
        public TsdbStats tsdb = new TsdbStats();
        /** 通知统计。 */
        public NotifyStats notify = new NotifyStats();
        /** WebSocket 当前连接数。 */
        public long wsConnections;
        /** 告警引擎统计。 */
        public AlertStats alert = new AlertStats();
        /** 节点统计。 */
        public NodeStats nodes = new NodeStats();
    }

    /** 返回当前自监控快照。 */
    public Snapshot snapshot() {
        long now = clock.getAsLong();
        Snapshot s = new Snapshot();
        s.version = version;
        s.node = node;
        s.startedAt = startedAt;
        s.uptimeSeconds = Math.max(0, (now - startedAt) / 1000L);
        s.collectedAt = now;
        s.goroutines = ManagementFactory.getThreadMXBean().getThreadCount();
        Runtime rt = Runtime.getRuntime();
        s.heapAllocBytes = Math.max(0, rt.totalMemory() - rt.freeMemory());
        long gc = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = bean.getCollectionCount();
            if (count > 0) {
                gc += count;
            }
        }
        s.gcCount = gc;
        s.http.requests = httpRequests.get();
        s.http.errors = httpErrors.get();
        s.tsdb.writeTotal = writeTotal.get();
        s.tsdb.writeErrors = writeErrors.get();
        s.tsdb.queryTotal = queryTotal.get();
        s.tsdb.queryErrors = queryErrors.get();
        IntSupplier ws = wsConnections;
        if (ws != null) {
            s.wsConnections = ws.getAsInt();
        }
        s.alert.evalTotal = evalTotal.get();
        s.alert.evalIntervalSeconds = evalIntervalSeconds;
        s.alert.evalAgeSeconds = -1;
        long last = evalLast.get();
        if (last > 0) {
            s.alert.evalAgeSeconds = now / 1000L - last;
        }
        Supplier<int[]> alerts = alertStats;
        if (alerts != null) {
            int[] counts = alerts.get();
            if (counts != null && counts.length >= 2) {
                s.alert.firing = counts[0];
                s.alert.suppressed = counts[1];
            }
        }
        Supplier<int[]> nodes = nodeStats;
        if (nodes != null) {
            int[] counts = nodes.get();
            if (counts != null && counts.length >= 2) {
                s.nodes.online = counts[0];
                s.nodes.total = counts[1];
            }
        }
        synchronized (notifyLock) {
            for (Map.Entry<String, Long> e : notifySent.entrySet()) {
                ChannelStats c = s.notify.byChannel.computeIfAbsent(e.getKey(), k -> new ChannelStats());
                c.sent = e.getValue();
                s.notify.sent += e.getValue();
            }
            for (Map.Entry<String, Long> e : notifyFailed.entrySet()) {
                ChannelStats c = s.notify.byChannel.computeIfAbsent(e.getKey(), k -> new ChannelStats());
                c.failed = e.getValue();
                s.notify.failed += e.getValue();
            }
        }
        return s;
    }

    /**
     * 把当前快照转换为可写入时序库的指标集合：节点标签为主机名，附加 kind=server；
     * 通知渠道额外带 channel 标签。
     *
     * @param nowMs 指标时间戳（毫秒）
     * @return 指标列表
     */
    public List<Metric> metrics(long nowMs) {
        Snapshot s = snapshot();
        List<Metric> out = new ArrayList<>();
        add(out, "self_uptime_seconds", s.uptimeSeconds, nowMs, null);
        add(out, "self_goroutines", s.goroutines, nowMs, null);
        add(out, "self_heap_alloc_bytes", s.heapAllocBytes, nowMs, null);
        add(out, "self_gc_total", s.gcCount, nowMs, null);
        add(out, "self_http_requests_total", s.http.requests, nowMs, null);
        add(out, "self_http_errors_total", s.http.errors, nowMs, null);
        add(out, "self_tsdb_write_total", s.tsdb.writeTotal, nowMs, null);
        add(out, "self_tsdb_write_errors_total", s.tsdb.writeErrors, nowMs, null);
        add(out, "self_tsdb_query_total", s.tsdb.queryTotal, nowMs, null);
        add(out, "self_tsdb_query_errors_total", s.tsdb.queryErrors, nowMs, null);
        add(out, "self_notify_sent_total", s.notify.sent, nowMs, null);
        add(out, "self_notify_failed_total", s.notify.failed, nowMs, null);
        add(out, "self_ws_connections", s.wsConnections, nowMs, null);
        add(out, "self_alert_eval_total", s.alert.evalTotal, nowMs, null);
        add(out, "self_alert_eval_age_seconds", s.alert.evalAgeSeconds, nowMs, null);
        add(out, "self_alert_firing", s.alert.firing, nowMs, null);
        add(out, "self_alert_suppressed", s.alert.suppressed, nowMs, null);
        add(out, "self_nodes_online", s.nodes.online, nowMs, null);
        add(out, "self_nodes_total", s.nodes.total, nowMs, null);
        for (Map.Entry<String, ChannelStats> e : s.notify.byChannel.entrySet()) {
            add(out, "self_notify_sent_channel_total", e.getValue().sent, nowMs, e.getKey());
            add(out, "self_notify_failed_channel_total", e.getValue().failed, nowMs, e.getKey());
        }
        return out;
    }

    /** 追加一条带 kind=server（及可选 channel）标签的指标。 */
    private void add(List<Metric> out, String name, double value, long timestamp, String channel) {
        Metric m = new Metric();
        m.node = node;
        m.name = name;
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("kind", "server");
        if (channel != null) {
            labels.put("channel", channel);
        }
        m.labels = labels;
        m.value = value;
        m.timestamp = timestamp;
        out.add(m);
    }
}
