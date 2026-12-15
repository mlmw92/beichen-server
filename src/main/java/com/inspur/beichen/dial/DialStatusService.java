package com.inspur.beichen.dial;

import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 对外状态页（免登录）：只暴露显式勾选 {@code public} 且启用中的拨测任务，
 * 并且只返回名称/类型/是否可用/延迟/24h 可用率/最近检查时间——
 * 刻意不含 target、节点名与错误原文。
 */
public class DialStatusService {

    /** 一天毫秒数。 */
    private static final long DAY_MS = 24L * 3600 * 1000;
    /** 可用率聚合步长（1 小时）。 */
    private static final long UPTIME_STEP_MS = 3_600_000L;

    /**
     * 序列最新值。
     *
     * @param value     最新值
     * @param timestamp 时间戳
     */
    private record Last(double value, long timestamp) {
    }

    /**
     * 24 小时可用率。
     *
     * @param pct           可用率百分比
     * @param lastTimestamp 最近采样时间
     */
    private record Uptime(double pct, long lastTimestamp) {
    }

    /** 任务存储。 */
    private final DialTaskStore store;
    /** 时序查询客户端。 */
    private final VmQueryClient vm;
    /** 时钟。 */
    private final LongSupplier clock;

    /** 创建 DialStatusService 实例，接收DialTaskStore、VmQueryClient。 */
    public DialStatusService(DialTaskStore store, VmQueryClient vm) {
        this(store, vm, System::currentTimeMillis);
    }

    /** 创建 DialStatusService 实例，接收DialTaskStore、VmQueryClient、LongSupplier。 */
    public DialStatusService(DialTaskStore store, VmQueryClient vm, LongSupplier clock) {
        this.store = store;
        this.vm = vm;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 汇总公开且启用任务的对外状态（整体状态 up/down/partial/unknown）。 */
    public Map<String, Object> status() {
        long now = clock.getAsLong();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updatedAt", now);
        out.put("overall", "unknown");
        List<Map<String, Object>> items = new ArrayList<>();

        List<DialTask> tasks = new ArrayList<>();
        for (DialTask t : store.list()) {
            if (t.isPublic() && t.enabled()) {
                tasks.add(t);
            }
        }
        if (tasks.isEmpty()) {
            out.put("items", items);
            return out;
        }

        Map<String, Last> upBySeries = lastValues(instant("dial_test_up"));
        Map<String, Last> latBySeries = lastValues(instant("dial_test_latency"));

        int up = 0;
        int known = 0;
        for (DialTask task : tasks) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", task.name());
            item.put("type", task.type());
            item.put("status", "unknown");
            item.put("latencyMs", 0.0);
            item.put("uptime", -1.0);
            item.put("lastCheckAt", 0L);

            Last upLast = upBySeries.get(task.name());
            long lastCheckAt = 0;
            if (upLast != null) {
                if (upLast.value() > 0) {
                    item.put("status", "up");
                    up++;
                } else {
                    item.put("status", "down");
                }
                known++;
                lastCheckAt = upLast.timestamp();
                item.put("lastCheckAt", lastCheckAt);
            }
            Last latLast = latBySeries.get(task.name());
            if (latLast != null) {
                item.put("latencyMs", latLast.value());
            }
            Uptime uptime = uptime(task, now);
            if (uptime != null) {
                item.put("uptime", uptime.pct());
                if (uptime.lastTimestamp() > lastCheckAt) {
                    item.put("lastCheckAt", uptime.lastTimestamp());
                }
            }
            items.add(item);
        }

        if (known == 0) {
            out.put("overall", "unknown");
        } else if (up == known && known == items.size()) {
            out.put("overall", "up");
        } else if (up == 0) {
            out.put("overall", "down");
        } else {
            out.put("overall", "partial");
        }
        out.put("items", items);
        return out;
    }

    /** 容错即时查询（失败返回空列表）。 */
    private List<Series> instant(String metric) {
        try {
            return vm.queryInstant("", metric, Map.of());
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 同名多序列取最差值（可用性 0 低于 1）；与 Go 版 seriesLastValues 一致。 */
    private static Map<String, Last> lastValues(List<Series> series) {
        Map<String, Last> out = new LinkedHashMap<>();
        for (Series s : series) {
            String name = s.labels() == null ? "" : s.labels().getOrDefault("name", "");
            if (name.isEmpty() || s.points() == null || s.points().isEmpty()) {
                continue;
            }
            Point last = s.points().get(s.points().size() - 1);
            Last cur = out.get(name);
            if (cur != null && cur.value() <= last.value()) {
                continue;
            }
            out.put(name, new Last(last.value(), last.timestamp()));
        }
        return out;
    }

    /** 计算任务 24 小时可用率（多条序列取最差值）。 */
    private Uptime uptime(DialTask task, long now) {
        List<Series> series;
        try {
            series = vm.queryRange("", "dial_test_up", Map.of("name", task.name()),
                    now - DAY_MS, now, UPTIME_STEP_MS);
        } catch (RuntimeException e) {
            return null;
        }
        double worst = -1;
        long lastTs = 0;
        for (Series s : series) {
            if (s.points() == null || s.points().isEmpty()) {
                continue;
            }
            double sum = 0;
            int n = 0;
            for (Point p : s.points()) {
                sum += p.value();
                n++;
                if (p.timestamp() > lastTs) {
                    lastTs = p.timestamp();
                }
            }
            if (n == 0) {
                continue;
            }
            double pct = sum / n * 100;
            if (worst < 0 || pct < worst) {
                worst = pct;
            }
        }
        if (worst < 0) {
            return null;
        }
        return new Uptime(roundTo1(worst), lastTs);
    }

    /** 四舍五入保留一位小数。 */
    private static double roundTo1(double v) {
        return Math.floor(v * 10 + 0.5) / 10.0;
    }
}
