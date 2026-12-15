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

    /** 单个分组桶：保存尚未冲刷的事件与首次/上次冲刷时间。 */
    private static final class Bucket {
        /** 等待冲刷的事件。 */
        final List<AlertEvent> pending = new ArrayList<>();
        /** 本代分组的创建时间（用于收敛窗口判断）。 */
        long firstAt;
        /** 上次冲刷（或创建）时间，用于计算 groupWait/groupInterval。 */
        long lastFlushAt;
        /** 是否已经冲刷过一次（决定使用 groupWait 还是 groupInterval）。 */
        boolean everFlushed;

        Bucket(long now) {
            firstAt = now;
            lastFlushAt = now;
        }
    }

    /** 分组维度标签键。 */
    private final List<String> by;
    /** 首次分组等待时长（毫秒）。 */
    private final long waitMs;
    /** 后续汇总间隔（毫秒）。 */
    private final long intervalMs;
    /** 到期分组事件的回调。 */
    private final Consumer<List<AlertEvent>> flush;
    /** 分组键到桶的映射，保持插入顺序。 */
    private final Map<String, Bucket> groups = new LinkedHashMap<>();
    /** 是否开启收敛。 */
    private boolean converge;
    /** 收敛聚类维度。 */
    private List<String> convergeBy = List.of();
    /** 收敛窗口（毫秒），超过后旧代立即发出。 */
    private long windowMs;

    /**
     * 构造分组器。
     *
     * @param by         分组维度键，空时默认按 name 分组
     * @param waitMs     首次等待时长，非正数时默认 30 秒
     * @param intervalMs 后续汇总间隔，非正数时默认 5 分钟
     * @param flush      冲刷回调，可为 null（仅保留分组不输出）
     */
    public Grouper(List<String> by, long waitMs, long intervalMs,
                   Consumer<List<AlertEvent>> flush) {
        this.by = by == null || by.isEmpty() ? List.of("name") : List.copyOf(by);
        this.waitMs = waitMs > 0 ? waitMs : 30_000;
        this.intervalMs = intervalMs > 0 ? intervalMs : 300_000;
        this.flush = flush;
    }

    /**
     * 配置收敛模式。
     *
     * @param enabled    是否开启收敛
     * @param convergeBy 收敛聚类维度，空时默认 rule + severity
     * @param windowMs   收敛窗口，非正数时默认 10 分钟
     */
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

    /**
     * 把事件加入对应分组桶；若桶已超过收敛窗口则先把旧代发出再重新计时。
     *
     * @param event 告警事件
     * @param now   当前时间戳（毫秒）
     */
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

    /** 通过回调发出事件副本；空列表或回调为空时忽略。 */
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
