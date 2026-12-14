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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 受控 fail2ban 入侵防御任务存储，落到配置文档命名空间 {@code defense_tasks}（明文 JSON），
 * 任务状态机：queued → delivered → running → succeeded / failed / expired。
 *
 * <p>落盘前自动回收超时未完成任务，并在超量（超过 500 条）时只丢弃最老的已结束任务；
 * 未结束任务永不被裁剪。加载时同样自愈并写回。</p>
 */
public class DefenseStore {

    private static final Logger LOG = LoggerFactory.getLogger(DefenseStore.class);
    public static final String NAMESPACE = "defense_tasks";
    public static final long TASK_TTL_MS = 30 * 60 * 1000L;
    public static final int MAX_TASKS = 500;

    private static final String STATE_QUEUED = "queued";
    private static final String STATE_DELIVERED = "delivered";
    private static final String STATE_RUNNING = "running";
    private static final String STATE_SUCCEEDED = "succeeded";
    private static final String STATE_FAILED = "failed";
    private static final String STATE_EXPIRED = "expired";

    private final ConfigDocumentPersister persister;
    private final ObjectMapper om = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final LongSupplier clock;
    private final Object lock = new Object();
    final Map<String, DefenseTask> tasks = new LinkedHashMap<>();
    final Map<String, Boolean> caps = new LinkedHashMap<>();
    private Exception loadError;

    public DefenseStore(ConfigDocumentStore documents) {
        this(documents, System::currentTimeMillis);
    }

    public DefenseStore(ConfigDocumentStore documents, LongSupplier clock) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "json");
        this.clock = clock;
        load();
    }

    public Exception loadError() {
        return loadError;
    }

    static class Snapshot {
        public List<DefenseTask> tasks;
        public Map<String, Boolean> caps;
    }

    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = e;
            LOG.error("读取防护任务失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            Snapshot snap = om.readValue(data, Snapshot.class);
            if (snap != null) {
                if (snap.tasks != null) {
                    for (DefenseTask t : snap.tasks) {
                        if (t == null || t.id == null || t.id.isEmpty()) {
                            continue;
                        }
                        tasks.put(t.id, t);
                    }
                }
                if (snap.caps != null) {
                    caps.putAll(snap.caps);
                }
            }
        } catch (Exception e) {
            loadError = e;
            LOG.error("解析防护任务失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        boolean expired = expireOverdue(clock.getAsLong());
        int dropped = prune();
        if (expired || dropped > 0) {
            LOG.warn("防护任务存储已自动裁剪: expired={}, dropped={}, kept={}", expired, dropped, tasks.size());
            save();
        }
    }

    /** 把超时未完成的任务回收为 expired；返回是否有改动。 */
    boolean expireOverdue(long now) {
        synchronized (lock) {
            boolean changed = false;
            for (DefenseTask t : tasks.values()) {
                if (isFinished(t.state)) {
                    continue;
                }
                if (t.expiresAt > 0 && now > t.expiresAt) {
                    t.state = STATE_EXPIRED;
                    t.message = "任务超时未完成";
                    changed = true;
                }
            }
            return changed;
        }
    }

    /** 超限时丢弃最老的已结束任务，返回丢弃条数；未结束任务永不丢弃。 */
    int prune() {
        synchronized (lock) {
            if (tasks.size() <= MAX_TASKS) {
                return 0;
            }
            List<DefenseTask> finished = new ArrayList<>();
            for (DefenseTask t : tasks.values()) {
                if (isFinished(t.state)) {
                    finished.add(t);
                }
            }
            finished.sort(Comparator.comparingLong((DefenseTask t) -> t.createdAt)
                    .thenComparing(t -> t.id == null ? "" : t.id));
            int dropped = 0;
            for (DefenseTask t : finished) {
                if (tasks.size() <= MAX_TASKS) {
                    break;
                }
                tasks.remove(t.id);
                dropped++;
            }
            return dropped;
        }
    }

    private static boolean isFinished(String state) {
        return STATE_SUCCEEDED.equals(state) || STATE_FAILED.equals(state) || STATE_EXPIRED.equals(state);
    }

    void save() {
        if (loadError != null) {
            LOG.error("防护任务存储处于读取失败状态，已跳过写入: {}", loadError.getMessage());
            return;
        }
        expireOverdue(clock.getAsLong());
        prune();
        Snapshot snap = new Snapshot();
        synchronized (lock) {
            snap.tasks = new ArrayList<>(tasks.values());
            snap.caps = new LinkedHashMap<>(caps);
        }
        try {
            byte[] data = om.writerWithDefaultPrettyPrinter().writeValueAsBytes(snap);
            persister.save(data, "");
        } catch (Exception e) {
            LOG.warn("防护任务存储写入失败", e);
        }
    }

    /** 创建防护任务（初始 queued），operator/operatorIP 用于白名单与审计。 */
    public DefenseTask create(DefenseCommand cmd, String operator, String operatorIP) {
        if (cmd.createdAt == 0) {
            cmd.createdAt = clock.getAsLong();
        }
        if (cmd.expiresAt == 0) {
            cmd.expiresAt = cmd.createdAt + TASK_TTL_MS;
        }
        DefenseTask t = new DefenseTask();
        t.id = cmd.id == null ? "" : cmd.id;
        t.type = cmd.type == null ? "" : cmd.type;
        t.node = cmd.node == null ? "" : cmd.node;
        t.ignoreIPs = cmd.ignoreIPs == null ? new ArrayList<>() : new ArrayList<>(cmd.ignoreIPs);
        t.createdAt = cmd.createdAt;
        t.expiresAt = cmd.expiresAt;
        t.state = STATE_QUEUED;
        t.operator = operator;
        t.operatorIP = operatorIP;
        synchronized (lock) {
            tasks.put(t.id, t);
        }
        save();
        return t;
    }

    /** 领取某节点最早的 queued 任务，置为 delivered 并返回指令副本；无则返回 null。 */
    public DefenseCommand take(String node) {
        DefenseTask picked = null;
        String expiredId = null;
        long now = clock.getAsLong();
        synchronized (lock) {
            for (DefenseTask t : tasks.values()) {
                if (Objects.equals(t.node, node) && STATE_QUEUED.equals(t.state)) {
                    picked = t;
                    break;
                }
            }
            if (picked == null) {
                return null;
            }
            if (picked.expiresAt > 0 && now > picked.expiresAt) {
                picked.state = STATE_EXPIRED;
                expiredId = picked.id;
            } else {
                picked.state = STATE_DELIVERED;
                picked.deliveredAt = now;
            }
        }
        if (expiredId != null) {
            save();
            return null;
        }
        save();
        DefenseCommand cmd = new DefenseCommand();
        cmd.id = picked.id;
        cmd.type = picked.type;
        cmd.node = picked.node;
        cmd.ignoreIPs = picked.ignoreIPs == null ? new ArrayList<>() : new ArrayList<>(picked.ignoreIPs);
        cmd.createdAt = picked.createdAt;
        cmd.expiresAt = picked.expiresAt;
        return cmd;
    }

    public void markRunning(String id) {
        long now = clock.getAsLong();
        synchronized (lock) {
            DefenseTask t = tasks.get(id);
            if (t == null || (!STATE_DELIVERED.equals(t.state) && !STATE_RUNNING.equals(t.state))) {
                return;
            }
            t.state = STATE_RUNNING;
            t.runningAt = now;
        }
        save();
    }

    /** 应用 Agent 回执：仅 delivered/running 可推进状态；succeeded/failed 标记完成时间。 */
    public void updateResult(DefenseCommandResult res) {
        if (res == null) {
            return;
        }
        long now = clock.getAsLong();
        synchronized (lock) {
            DefenseTask t = tasks.get(res.commandId == null ? "" : res.commandId);
            if (t == null) {
                return;
            }
            switch (res.state == null ? "" : res.state) {
                case STATE_RUNNING -> {
                    if (STATE_DELIVERED.equals(t.state) || STATE_RUNNING.equals(t.state)) {
                        t.state = STATE_RUNNING;
                    }
                }
                case STATE_SUCCEEDED, STATE_FAILED -> {
                    if (STATE_DELIVERED.equals(t.state) || STATE_RUNNING.equals(t.state)) {
                        t.state = res.state;
                        t.doneAt = now;
                    }
                }
                default -> {
                    return;
                }
            }
            t.message = res.message == null ? "" : res.message;
        }
        save();
    }

    public DefenseTask get(String id) {
        synchronized (lock) {
            return tasks.get(id);
        }
    }

    public List<DefenseTask> list(String node) {
        List<DefenseTask> out = new ArrayList<>();
        synchronized (lock) {
            for (DefenseTask t : tasks.values()) {
                if (node != null && !node.isEmpty() && !Objects.equals(t.node, node)) {
                    continue;
                }
                out.add(t);
            }
        }
        out.sort(Comparator.comparingLong((DefenseTask t) -> t.createdAt).reversed());
        return out;
    }

    public DefenseTask latest(String node) {
        List<DefenseTask> list = list(node);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 周期回收超时未完成任务；有变化才写库。 */
    public void expireOverdue() {
        if (expireOverdue(clock.getAsLong())) {
            save();
        }
    }

    public void saveCap(String node, boolean supported) {
        synchronized (lock) {
            boolean current = Boolean.TRUE.equals(caps.get(node));
            if (current == supported) {
                return;
            }
            caps.put(node, supported);
        }
        save();
    }

    public boolean getCap(String node) {
        synchronized (lock) {
            return Boolean.TRUE.equals(caps.get(node));
        }
    }

    public Map<String, Boolean> allCaps() {
        synchronized (lock) {
            return new LinkedHashMap<>(caps);
        }
    }
}
