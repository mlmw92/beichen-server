package com.inspur.beichen.security;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 安全事件/基线/护栏风险/防护状态存储：落到配置文档命名空间 {@code security}（明文 JSON），
 * 与 Go 版共用同一份文档形状。
 *
 * <p>事件与基线数量相对稳定，写库采用合并策略：每轮上报只标脏，由定时 Flush（每 10 秒）
 * 与停机钩子统一写入，避免每次 Agent 上报都重写整份文档。加载/解析失败时置 {@code loadError}
 * 并拒绝后续写入，避免用空集合覆盖库里原数据。</p>
 */
public class SecurityStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(SecurityStore.class);
    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "security";
    /** 保留事件上限。 */
    public static final int MAX_EVENTS = 2000;

    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** JSON 序列化器。 */
    private final ObjectMapper om = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** 时钟。 */
    private final LongSupplier clock;
    /** 并发保护锁。 */
    private final Object lock = new Object();

    /** 安全事件列表（按插入顺序，超出上限从头部裁剪）。 */
    private final List<SecurityEvent> events = new ArrayList<>();
    /** 节点 -> 最新安全基线。 */
    private final Map<String, SecurityBaseline> baseline = new LinkedHashMap<>();
    /** 节点 -> 最新防护状态。 */
    private final Map<String, DefenseStatus> defenseStatus = new LinkedHashMap<>();
    /** 节点 -> 护栏风险状态。 */
    private final Map<String, GuardRiskState> guardRisks = new LinkedHashMap<>();
    /** 是否有待落盘变更。 */
    private boolean dirty;
    /** 加载错误。 */
    private Exception loadError;

    /** 创建 SecurityStore 实例，接收ConfigDocumentStore。 */
    public SecurityStore(ConfigDocumentStore documents) {
        this(documents, System::currentTimeMillis);
    }

    /** 创建 SecurityStore 实例，接收ConfigDocumentStore、LongSupplier。 */
    public SecurityStore(ConfigDocumentStore documents, LongSupplier clock) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "json");
        this.clock = clock;
        load();
    }

    /** 仅用于测试：构造任意持久化后端。 */
    SecurityStore(ConfigDocumentPersister persister, LongSupplier clock) {
        this.persister = persister;
        this.clock = clock;
        load();
    }

    /** 返回加载错误。 */
    public Exception loadError() {
        return loadError;
    }

    /** 返回注入的时钟。 */
    public LongSupplier clock() {
        return clock;
    }

    /** 持久化快照结构。 */
    static class Snapshot {
        /** 事件列表。 */
        public List<SecurityEvent> events;
        /** 安全基线。 */
        public Map<String, SecurityBaseline> baseline;
        /** 防护状态。 */
        public Map<String, DefenseStatus> defenseStatus;
        /** 护栏风险。 */
        public Map<String, GuardRiskState> guardRisks;
    }

    /** 加载安全存储文档；失败时记录错误并拒绝后续写入。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = e;
            LOG.error("读取安全存储失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            Snapshot snap = om.readValue(data, Snapshot.class);
            if (snap != null) {
                if (snap.events != null) {
                    for (SecurityEvent e : snap.events) {
                        if (e != null) {
                            events.add(e);
                        }
                    }
                }
                if (snap.baseline != null) {
                    snap.baseline.forEach((k, v) -> {
                        if (v != null) {
                            baseline.put(k, v);
                        }
                    });
                }
                if (snap.defenseStatus != null) {
                    snap.defenseStatus.forEach((k, v) -> {
                        if (v != null) {
                            defenseStatus.put(k, v);
                        }
                    });
                }
                if (snap.guardRisks != null) {
                    snap.guardRisks.forEach((k, v) -> {
                        if (v != null) {
                            if (v.risks == null) {
                                v.risks = new ArrayList<>();
                            }
                            guardRisks.put(k, v);
                        }
                    });
                }
            }
        } catch (Exception e) {
            loadError = e;
            LOG.error("解析安全存储失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /** 标记有待落盘变更。 */
    private void markDirty() {
        synchronized (lock) {
            dirty = true;
        }
    }

    /** 立即写入待落盘变更（没有变更时 no-op）。 */
    public void flush() {
        boolean need;
        synchronized (lock) {
            need = dirty;
            dirty = false;
        }
        if (need) {
            save();
        }
    }

    /** 将内存快照写入配置文档（加载失败状态下跳过）。 */
    private void save() {
        if (loadError != null) {
            LOG.error("安全存储处于读取失败状态，已跳过写入: {}", loadError.getMessage());
            return;
        }
        Snapshot snap = new Snapshot();
        synchronized (lock) {
            snap.events = new ArrayList<>(events);
            snap.baseline = new LinkedHashMap<>(baseline);
            snap.defenseStatus = new LinkedHashMap<>(defenseStatus);
            snap.guardRisks = new LinkedHashMap<>(guardRisks);
        }
        try {
            byte[] data = om.writerWithDefaultPrettyPrinter().writeValueAsBytes(snap);
            persister.save(data, "");
        } catch (Exception e) {
            LOG.warn("安全存储写入失败", e);
        }
    }

    /** 接收来自某节点的安全事件与基线；事件按 ID 去重并派生死循环 sudo 高危命令事件。 */
    public void ingest(String node, List<SecurityEvent> incoming, SecurityBaseline incomingBaseline) {
        boolean hasEvents = incoming != null && !incoming.isEmpty();
        if (!hasEvents && incomingBaseline == null) {
            return;
        }
        boolean changed = false;
        synchronized (lock) {
            if (hasEvents) {
                Set<String> seen = new LinkedHashSet<>();
                for (SecurityEvent existing : events) {
                    seen.add(existing.id == null ? "" : existing.id);
                }
                for (SecurityEvent raw : incoming) {
                    if (raw == null) {
                        continue;
                    }
                    if (raw.node == null || raw.node.isEmpty()) {
                        raw.node = node == null ? "" : node;
                    }
                    if (raw.id == null) {
                        raw.id = "";
                    }
                    if (raw.category == null) {
                        raw.category = "";
                    }
                    if (raw.severity == null) {
                        raw.severity = "";
                    }
                    if (raw.message == null) {
                        raw.message = "";
                    }
                    if (!seen.add(raw.id)) {
                        continue;
                    }
                    events.add(raw.copy());
                    changed = true;
                    for (SecurityEvent derived : HighRiskScanner.deriveHighRisk(raw)) {
                        if (derived.id == null) {
                            derived.id = "";
                        }
                        if (!seen.add(derived.id)) {
                            continue;
                        }
                        events.add(derived);
                        changed = true;
                    }
                }
                if (events.size() > MAX_EVENTS) {
                    events.subList(0, events.size() - MAX_EVENTS).clear();
                }
            }
            if (incomingBaseline != null) {
                SecurityBaseline b = incomingBaseline;
                if (b.node == null || b.node.isEmpty()) {
                    b.node = node == null ? "" : node;
                }
                if (!baselineEqual(baseline.get(b.node), b)) {
                    changed = true;
                }
                baseline.put(b.node, b.copy());
            }
        }
        if (changed) {
            markDirty();
        }
    }

    /** 比较两份基线内容是否完全相同（用于判断是否需要标脏）。 */
    private static boolean baselineEqual(SecurityBaseline a, SecurityBaseline b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (!Objects.equals(a.node, b.node)
                || !Objects.equals(a.nodeIp, b.nodeIp)
                || !Objects.equals(a.displayName, b.displayName)
                || Double.compare(a.score, b.score) != 0) {
            return false;
        }
        List<SecurityBaselineItem> ia = a.items == null ? List.of() : a.items;
        List<SecurityBaselineItem> ib = b.items == null ? List.of() : b.items;
        if (a.items == null && b.items != null || a.items != null && b.items == null) {
            return false;
        }
        if (ia.size() != ib.size()) {
            return false;
        }
        for (int i = 0; i < ia.size(); i++) {
            SecurityBaselineItem x = ia.get(i);
            SecurityBaselineItem y = ib.get(i);
            if (x == null || y == null) {
                if (x != y) return false;
                continue;
            }
            if (!Objects.equals(x.key, y.key) || !Objects.equals(x.name, y.name)
                    || x.pass != y.pass || !Objects.equals(x.severity, y.severity)
                    || Double.compare(x.weight, y.weight) != 0
                    || Double.compare(x.score, y.score) != 0
                    || !Objects.equals(x.detail, y.detail)) {
                return false;
            }
        }
        return true;
    }

    /** 当前事件总数。 */
    public int count() {
        synchronized (lock) {
            return events.size();
        }
    }

    /** 安全事件列表（按插入倒序，即最新在前），支持分类/节点精确筛选与 limit。 */
    public List<SecurityEvent> events(int limit, String category, String node) {
        synchronized (lock) {
            List<SecurityEvent> out = new ArrayList<>();
            for (int i = events.size() - 1; i >= 0; i--) {
                SecurityEvent e = events.get(i);
                if (category != null && !category.isEmpty() && !category.equals(e.category)) {
                    continue;
                }
                if (node != null && !node.isEmpty() && !node.equals(e.node)) {
                    continue;
                }
                out.add(e.copy());
                if (limit > 0 && out.size() >= limit) {
                    break;
                }
            }
            return out;
        }
    }

    /** 返回全部基线副本（按评分升序、节点名升序）。 */
    public List<SecurityBaseline> baselines() {
        List<SecurityBaseline> out = new ArrayList<>();
        synchronized (lock) {
            for (SecurityBaseline b : baseline.values()) {
                out.add(b.copy());
            }
        }
        out.sort(Comparator.comparingDouble((SecurityBaseline b) -> b.score)
                .thenComparing(b -> b.node == null ? "" : b.node));
        return out;
    }

    /** 安全中心摘要数据。 */
    public static class SecuritySummary {
        /** 平均基线评分。 */
        public double score;
        /** 事件总数。 */
        public int eventCount;
        /** 存在 critical/warning 事件的节点数。 */
        public int riskNodes;
        /** FIM 变更事件数。 */
        public int fimChanges;
        /** 有基线数据的主机数。 */
        public int baselineHosts;
        /** 生成时间。 */
        public long generatedAt;

        /** 构造安全评分摘要。 */
        public SecuritySummary(double score, int eventCount, int riskNodes,
                               int fimChanges, int baselineHosts, long generatedAt) {
            this.score = score;
            this.eventCount = eventCount;
            this.riskNodes = riskNodes;
            this.fimChanges = fimChanges;
            this.baselineHosts = baselineHosts;
            this.generatedAt = generatedAt;
        }
    }

    /** 用存储时钟计算摘要。 */
    public SecuritySummary summary() {
        return summary(clock);
    }

    /** 用指定时钟计算摘要：平均基线评分、事件统计与风险节点数。 */
    public SecuritySummary summary(LongSupplier now) {
        double totalScore = 0;
        int baselineCount;
        int fimChanges = 0;
        int eventCount;
        Set<String> riskNodes = new LinkedHashSet<>();
        synchronized (lock) {
            baselineCount = baseline.size();
            for (SecurityBaseline b : baseline.values()) {
                totalScore += b.score;
            }
            eventCount = events.size();
            for (SecurityEvent e : events) {
                if ("fim".equals(e.category)) {
                    fimChanges++;
                }
                if ("critical".equals(e.severity) || "warning".equals(e.severity)) {
                    riskNodes.add(e.node == null ? "" : e.node);
                }
            }
        }
        double score = baselineCount > 0 ? totalScore / baselineCount : 0.0;
        return new SecuritySummary(score, eventCount, riskNodes.size(), fimChanges,
                baselineCount, now.getAsLong());
    }

    /** 更新某节点最新入侵防护状态；仅 UpdatedAt 变化不触发写库。 */
    public void saveDefenseStatus(String node, DefenseStatus st) {
        if (node == null || node.isEmpty() || st == null) {
            return;
        }
        DefenseStatus copy = st.copy();
        if (copy.node == null || copy.node.isEmpty()) {
            copy.node = node;
        }
        boolean changed;
        synchronized (lock) {
            DefenseStatus prev = defenseStatus.get(node);
            changed = prev == null || !prev.sameContent(copy);
            defenseStatus.put(node, copy);
        }
        if (changed) {
            markDirty();
        }
    }

    /** 读取节点防护状态副本，无记录返回 null。 */
    public DefenseStatus getDefenseStatus(String node) {
        synchronized (lock) {
            DefenseStatus st = defenseStatus.get(node);
            return st == null ? null : st.copy();
        }
    }

    /** 返回全部节点防护状态副本。 */
    public List<DefenseStatus> listDefenseStatus() {
        synchronized (lock) {
            List<DefenseStatus> out = new ArrayList<>(defenseStatus.size());
            for (DefenseStatus st : defenseStatus.values()) {
                out.add(st.copy());
            }
            return out;
        }
    }

    /**
     * 保存节点护栏风险状态；首次出现的风险派生一条去重事件。
     * {@code reported} 对应上报体里 guardRisks 是否为 null（旧 Agent 未上报该字段）。
     */
    public void saveGuardRisks(String node, List<GuardRisk> risks, boolean reported) {
        if (node == null || node.isEmpty()) {
            return;
        }
        long now = clock.getAsLong();
        List<GuardRisk> normalized = new ArrayList<>();
        if (risks != null) {
            for (GuardRisk r : risks) {
                normalized.add(r == null ? new GuardRisk() : r.normalized());
            }
        }
        boolean changed;
        synchronized (lock) {
            GuardRiskState prev = guardRisks.get(node);
            boolean had = prev != null;
            GuardRiskState next = new GuardRiskState();
            next.node = node;
            next.risks = normalized;
            next.reported = reported;
            next.reportedAt = now;
            guardRisks.put(node, next);

            Set<String> seen = new LinkedHashSet<>();
            for (SecurityEvent e : events) {
                seen.add(e.id == null ? "" : e.id);
            }
            int added = 0;
            for (GuardRisk r : normalized) {
                String id = guardRiskEventId(node, r);
                if (!seen.add(id)) {
                    continue;
                }
                added++;
                SecurityEvent ev = new SecurityEvent();
                ev.id = id;
                ev.node = node;
                ev.category = "guard_risk";
                ev.severity = "critical";
                ev.message = r.describe();
                Map<String, String> detail = new LinkedHashMap<>();
                detail.put("kind", r.kind);
                detail.put("allowedDir", r.allowedDir);
                detail.put("exposed", r.exposed);
                detail.put("unit", r.unit == null ? "" : r.unit);
                ev.detail = detail;
                ev.timestamp = now;
                events.add(ev);
            }
            if (events.size() > MAX_EVENTS) {
                events.subList(0, events.size() - MAX_EVENTS).clear();
            }
            changed = added > 0 || !had || prev.reported != reported
                    || !sameGuardRisks(prev.risks, normalized);
        }
        if (changed) {
            save();
        }
    }

    /** 比较两组护栏风险是否等价（忽略顺序，按摘要键计数比较）。 */
    static boolean sameGuardRisks(List<GuardRisk> a, List<GuardRisk> b) {
        int lenA = a == null ? 0 : a.size();
        int lenB = b == null ? 0 : b.size();
        if (lenA != lenB) {
            return false;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (a != null) {
            for (GuardRisk r : a) {
                String key = (r == null ? new GuardRisk() : r.normalized()).summary();
                counts.merge(key, 1, Integer::sum);
            }
        }
        if (b != null) {
            for (GuardRisk r : b) {
                String key = (r == null ? new GuardRisk() : r.normalized()).summary();
                Integer n = counts.get(key);
                if (n == null || n == 0) {
                    return false;
                }
                counts.put(key, n - 1);
            }
        }
        return true;
    }

    /** 生成护栏风险去重事件 ID。 */
    static String guardRiskEventId(String node, GuardRisk r) {
        return node + "|guard_risk|" + HighRiskScanner.sha256Prefix8((r == null ? new GuardRisk() : r).summary());
    }

    /** 返回全部节点护栏风险状态副本（按节点名排序）。 */
    public List<GuardRiskState> listGuardRisks() {
        List<GuardRiskState> out = new ArrayList<>();
        synchronized (lock) {
            for (GuardRiskState s : guardRisks.values()) {
                out.add(s.copy());
            }
        }
        out.sort(Comparator.comparing(s -> s.node == null ? "" : s.node));
        return out;
    }

    /** 读取节点护栏风险状态副本；无记录返回空状态。 */
    public GuardRiskState getGuardRisks(String node) {
        synchronized (lock) {
            GuardRiskState s = guardRisks.get(node);
            return s == null ? new GuardRiskState() : s.copy();
        }
    }
}
