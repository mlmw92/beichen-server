package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 告警分组器：按 groupBy 标签聚合，首次等待 groupWait，之后每 groupInterval 汇总一次。
 * 收敛开启时以 convergeBy 取代 groupBy，使同规则、同级别的多节点告警合并为一组。
 *
 * <p>时间由调用方传入（评估循环使用同一时钟），便于测试与生产使用同一套判定。</p>
 */
public class Grouper {

    private static final class Bucket {
        final List<AlertEvent> pending = new ArrayList<>();
        long firstAt;
        long lastFlushAt;
        boolean everFlushed;

        Bucket(long now) {
            firstAt = now;
            lastFlushAt = now;
        }
    }

    private final List<String> by;
    private final long waitMs;
    private final long intervalMs;
    private final Consumer<List<AlertEvent>> flush;
    private final Map<String, Bucket> groups = new LinkedHashMap<>();
    private boolean converge;
    private List<String> convergeBy = List.of();
    private long windowMs;

    public Grouper(List<String> by, long waitMs, long intervalMs,
                   Consumer<List<AlertEvent>> flush) {
        this.by = by == null || by.isEmpty() ? List.of("name") : List.copyOf(by);
        this.waitMs = waitMs > 0 ? waitMs : 30_000;
        this.intervalMs = intervalMs > 0 ? intervalMs : 300_000;
        this.flush = flush;
    }

    public void setConverge(boolean enabled, List<String> convergeBy, long windowMs) {
        this.converge = enabled;
        this.convergeBy = convergeBy == null || convergeBy.isEmpty()
                ? List.of("rule", "severity") : List.copyOf(convergeBy);
        this.windowMs = windowMs > 0 ? windowMs : 600_000;
    }

    /** 按 groupBy 维度生成键。 */
    String key(AlertEvent e) {
        StringBuilder b = new StringBuilder();
        for (String k : by) {
            b.append(k).append('=').append(groupLabel(e, k)).append('|');
        }
        return b.toString();
    }

    /** 收敛开启时按 convergeBy 聚类；否则与 groupBy 完全一致。 */
    String clusterKey(AlertEvent e) {
        if (!converge) {
            return key(e);
        }
        StringBuilder b = new StringBuilder("~converge~");
        for (String k : convergeBy) {
            b.append(k).append('=').append(groupLabel(e, k)).append('|');
        }
        return b.toString();
    }

    public void add(AlertEvent event, long now) {
        String key = clusterKey(event);
        Bucket bucket = groups.get(key);
        if (bucket != null && windowMs > 0 && now - bucket.firstAt > windowMs) {
            // 旧代立即发出；新代从此刻重新计时（与 Go 版 flushKey 的代际口径一致）。
            emit(bucket.pending);
            bucket.pending.clear();
            bucket.firstAt = now;
            bucket.lastFlushAt = now;
            bucket.everFlushed = false;
        }
        if (bucket == null) {
            bucket = new Bucket(now);
            groups.put(key, bucket);
        }
        bucket.pending.add(event);
    }

    /** 冲刷到期的分组；返回本轮冲刷的组数（便于调用方观测）。 */
    public int flushDue(long now) {
        int count = 0;
        Iterator<Map.Entry<String, Bucket>> it = groups.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Bucket> entry = it.next();
            Bucket bucket = entry.getValue();
            if (bucket.pending.isEmpty()) {
                // 与 Go 版定时器一致：一个完整间隔内仍无事件的分组被回收，避免键基数导致的内存累积。
                if (bucket.everFlushed && now - bucket.lastFlushAt >= intervalMs) {
                    it.remove();
                }
                continue;
            }
            long elapsed = now - bucket.lastFlushAt;
            long required = bucket.everFlushed ? intervalMs : waitMs;
            if (elapsed < required) {
                continue;
            }
            emit(bucket.pending);
            bucket.pending.clear();
            bucket.firstAt = now;
            bucket.lastFlushAt = now;
            bucket.everFlushed = true;
            count++;
        }
        return count;
    }

    private void emit(List<AlertEvent> events) {
        if (events.isEmpty() || flush == null) {
            return;
        }
        flush.accept(new ArrayList<>(events));
    }

    /** 分组维度的标签值，与 Go 版 groupLabel 一致。 */
    static String groupLabel(AlertEvent e, String key) {
        return switch (key) {
            case "name" -> e.ruleName();
            case "rule" -> e.ruleId();
            case "host", "node" -> e.node();
            case "instance" -> e.instance();
            case "severity" -> e.severity();
            case "metric" -> e.metric();
            default -> "";
        };
    }
}
