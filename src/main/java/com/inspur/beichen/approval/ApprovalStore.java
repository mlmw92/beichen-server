package com.inspur.beichen.approval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 审批单状态机与持久化。
 *
 * <p>不可自批、超时失效、终态不可改写都集中在存储层：任何调用方都绕不过这些规则。</p>
 */
public class ApprovalStore {

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "approvals";
    /** 状态：待审批。 */
    public static final String STATE_PENDING = "pending";
    /** 状态：已批准（待执行）。 */
    public static final String STATE_APPROVED = "approved";
    /** 状态：已执行。 */
    public static final String STATE_EXECUTED = "executed";
    /** 状态：执行失败。 */
    public static final String STATE_FAILED = "failed";
    /** 状态：已驳回。 */
    public static final String STATE_REJECTED = "rejected";
    /** 状态：申请人已撤回。 */
    public static final String STATE_CANCELLED = "cancelled";
    /** 状态：超时失效。 */
    public static final String STATE_EXPIRED = "expired";

    /** 默认有效期（30 分钟）。 */
    public static final long DEFAULT_TTL_MS = 30 * 60_000L;
    /** 默认保留上限。 */
    public static final int DEFAULT_LIMIT = 500;

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalStore.class);
    /** JSON 序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 审批异常类别，用于接口层映射 HTTP 状态。 */
    public enum Error {
        NOT_FOUND, SELF_APPROVAL, NOT_PENDING, EXPIRED, NOT_REQUESTER
    }

    /** 审批状态机异常。 */
    public static class ApprovalException extends RuntimeException {
        private final Error kind;

        /** 构造异常，携带Error、String。 */
        public ApprovalException(Error kind, String message) {
            super(message);
            this.kind = kind;
        }

        /** 异常类别。 */
        public Error kind() {
            return kind;
        }
    }

    /** 列表过滤条件；资源范围由接口层另外施加。 */
    public static class Filter {
        /** 状态过滤。 */
        public String state;
        /** 申请人过滤。 */
        public String requester;
        /** 排除的申请人。 */
        public String excludeRequester;
        /** 返回条数上限。 */
        public int limit;

        /** 设置状态过滤。 */
        public Filter state(String value) {
            this.state = value;
            return this;
        }

        /** 设置申请人过滤。 */
        public Filter requester(String value) {
            this.requester = value;
            return this;
        }

        /** 设置排除申请人。 */
        public Filter excludeRequester(String value) {
            this.excludeRequester = value;
            return this;
        }

        /** 设置条数上限。 */
        public Filter limit(int value) {
            this.limit = value;
            return this;
        }
    }

    /** 持久化快照结构。 */
    private static class Snapshot {
        /** 审批单列表。 */
        public List<ApprovalRequest> requests = new ArrayList<>();
        /** 序号。 */
        public long seq;
    }

    /** 审批单内存索引（按 ID）。 */
    private final Map<String, ApprovalRequest> requests = new LinkedHashMap<>();
    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** 时钟。 */
    private final LongSupplier now;
    /** 已分配的最大序号。 */
    private long seq;
    /** 保留上限。 */
    private int limit = DEFAULT_LIMIT;
    /** 加载错误信息。 */
    private String loadError;

    /** 创建 ApprovalStore 实例，接收ConfigDocumentPersister。 */
    public ApprovalStore(ConfigDocumentPersister persister) {
        this(persister, System::currentTimeMillis);
    }

    /** 创建 ApprovalStore 实例，接收ConfigDocumentPersister、LongSupplier。 */
    public ApprovalStore(ConfigDocumentPersister persister, LongSupplier now) {
        this.persister = persister;
        this.now = now == null ? System::currentTimeMillis : now;
        load();
    }

    /** 返回加载错误信息。 */
    public String loadError() {
        return loadError;
    }

    /** 设置保留上限（仅接受正数）。 */
    public void setLimit(int value) {
        if (value > 0) {
            limit = value;
        }
    }

    /** 加载审批单文档；读取或解析失败时记录错误并禁止后续写入，避免覆盖原数据。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = "读取审批单存储失败: " + e.getMessage();
            LOG.error("读取审批单存储失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            Snapshot snap = OM.readValue(data, Snapshot.class);
            synchronized (this) {
                if (snap.requests != null) {
                    for (ApprovalRequest r : snap.requests) {
                        if (r != null && r.id != null && !r.id.isEmpty()) {
                            requests.put(r.id, r);
                        }
                    }
                }
                seq = snap.seq;
            }
            LOG.info("已加载审批单存储: {} 条", requests.size());
        } catch (Exception e) {
            loadError = "解析审批单存储失败: " + e.getMessage();
            LOG.error("解析审批单存储失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /** 持久化审批单快照（按创建时间排序）；加载失败状态下跳过写入。 */
    private void save() {
        if (loadError != null) {
            LOG.error("审批单存储处于读取失败状态，已跳过写入: {}", loadError);
            return;
        }
        Snapshot snap = new Snapshot();
        synchronized (this) {
            snap.requests = new ArrayList<>(requests.values());
            snap.seq = seq;
        }
        snap.requests.sort(Comparator
                .comparingLong((ApprovalRequest r) -> r.createdAt)
                .thenComparing(r -> r.id == null ? "" : r.id));
        try {
            persister.save(OM.writerWithDefaultPrettyPrinter().writeValueAsBytes(snap), "");
        } catch (Exception e) {
            LOG.warn("审批单写入失败", e);
        }
    }

    /** 登记审批单：生成 ID 与过期时间、置为 pending，并按上限淘汰最老终态单。 */
    public synchronized ApprovalRequest create(ApprovalRequest req, long ttlMillis) {
        if (ttlMillis <= 0) {
            ttlMillis = DEFAULT_TTL_MS;
        }
        if (req.id == null || req.id.isEmpty()) {
            req.id = "ap-" + (++seq);
        } else if (req.id.startsWith("ap-")) {
            try {
                seq = Math.max(seq, Long.parseLong(req.id.substring(3)));
            } catch (NumberFormatException ignored) {
                // 非数字 ID 不推进序号
            }
        }
        if (req.createdAt == 0) {
            req.createdAt = now.getAsLong();
        }
        req.expireAt = req.createdAt + ttlMillis;
        req.state = STATE_PENDING;
        requests.put(req.id, req);
        prune();
        save();
        return req;
    }

    /** 按 ID 读取审批单副本，不存在返回 null。 */
    public synchronized ApprovalRequest get(String id) {
        ApprovalRequest r = requests.get(id);
        return r == null ? null : r.copy();
    }

    /** 按条件列出审批单副本（超时 pending 先呈现为 expired），按创建时间倒序。 */
    public List<ApprovalRequest> list(Filter f) {
        Filter filter = f == null ? new Filter() : f;
        long current = now.getAsLong();
        List<ApprovalRequest> out = new ArrayList<>();
        synchronized (this) {
            for (ApprovalRequest r : requests.values()) {
                ApprovalRequest cp = r.copy();
                // 呈现必须在状态过滤之前：否则按 expired 筛选会查不到这些单子。
                if (STATE_PENDING.equals(cp.state) && cp.expired(current)) {
                    cp.state = STATE_EXPIRED;
                }
                if (filter.state != null && !filter.state.isEmpty() && !filter.state.equals(cp.state)) {
                    continue;
                }
                if (filter.requester != null && !filter.requester.isEmpty()
                        && !filter.requester.equals(cp.requester)) {
                    continue;
                }
                if (filter.excludeRequester != null && !filter.excludeRequester.isEmpty()
                        && filter.excludeRequester.equals(cp.requester)) {
                    continue;
                }
                out.add(cp);
            }
        }
        out.sort(Comparator
                .comparingLong((ApprovalRequest r) -> r.createdAt).reversed()
                .thenComparing((ApprovalRequest r) -> r.id == null ? "" : r.id, Comparator.reverseOrder()));
        int cap = filter.limit <= 0 ? 200 : filter.limit;
        return out.size() > cap ? new ArrayList<>(out.subList(0, cap)) : out;
    }

    /** 统计符合条件的审批单数量。 */
    public int count(Filter f) {
        return list(f).size();
    }

    /**
     * 给出审批结论。三层顺序：存在 → 仍是 pending → 不是自己提交的。
     * 先判状态再判自批：已被别人批过的单子再点一次，应提示“不在待审批状态”，
     * 否则会让人误以为换个人点就行。
     */
    public synchronized ApprovalRequest decide(String id, String approver, boolean approve, String note) {
        ApprovalRequest r = requests.get(id);
        if (r == null) {
            throw new ApprovalException(Error.NOT_FOUND, "审批单不存在");
        }
        if (!STATE_PENDING.equals(r.state)) {
            throw new ApprovalException(Error.NOT_PENDING, "审批单不在待审批状态（当前状态 " + r.state + "）");
        }
        long current = now.getAsLong();
        if (r.expired(current)) {
            r.state = STATE_EXPIRED;
            r.message = "超时未审批，动作未执行";
            save();
            throw new ApprovalException(Error.EXPIRED, "审批单已超时失效（动作未执行，需重新申请）");
        }
        if (approver != null && approver.equals(r.requester)) {
            throw new ApprovalException(Error.SELF_APPROVAL,
                    "不能批准自己提交的申请：双人复核要求由另一个人批准");
        }
        r.state = approve ? STATE_APPROVED : STATE_REJECTED;
        r.decidedBy = approver == null ? "" : approver;
        r.decidedAt = current;
        r.decision = note == null ? "" : note;
        save();
        return r;
    }

    /** 记录批准后的执行结果；只有 approved 能落这里。 */
    public synchronized ApprovalRequest markExecuted(String id, String taskId, RuntimeException error) {
        ApprovalRequest r = requests.get(id);
        if (r == null) {
            throw new ApprovalException(Error.NOT_FOUND, "审批单不存在");
        }
        if (!STATE_APPROVED.equals(r.state)) {
            throw new ApprovalException(Error.NOT_PENDING, "审批单不在已批准状态（当前状态 " + r.state + "）");
        }
        r.executedAt = now.getAsLong();
        if (error != null) {
            r.state = STATE_FAILED;
            r.message = error.getMessage() == null ? error.toString() : error.getMessage();
        } else {
            r.state = STATE_EXECUTED;
            r.taskId = taskId == null ? "" : taskId;
            r.message = "已按批准内容下发（任务 " + r.taskId + "）";
        }
        save();
        return r;
    }

    /** 申请人本人撤回待审批申请。 */
    public synchronized ApprovalRequest cancel(String id, String actor) {
        ApprovalRequest r = requests.get(id);
        if (r == null) {
            throw new ApprovalException(Error.NOT_FOUND, "审批单不存在");
        }
        if (actor == null || !actor.equals(r.requester)) {
            throw new ApprovalException(Error.NOT_REQUESTER, "只有申请人本人可以撤回该申请");
        }
        if (!STATE_PENDING.equals(r.state)) {
            throw new ApprovalException(Error.NOT_PENDING, "审批单不在待审批状态（当前状态 " + r.state + "）");
        }
        r.state = STATE_CANCELLED;
        r.decidedBy = actor == null ? "" : actor;
        r.decidedAt = now.getAsLong();
        r.decision = "申请人撤回";
        save();
        return r;
    }

    /** 把超时未审批的置为 expired，返回本次新过期条数。 */
    public synchronized int expireOverdue() {
        long current = now.getAsLong();
        int n = 0;
        for (ApprovalRequest r : requests.values()) {
            if (STATE_PENDING.equals(r.state) && r.expired(current)) {
                r.state = STATE_EXPIRED;
                r.message = "超时未审批，动作未执行";
                n++;
            }
        }
        if (n > 0) {
            save();
        }
        return n;
    }

    /** 只淘汰最老的终态；待审批的永不淘汰。 */
    private synchronized void prune() {
        if (requests.size() <= limit) {
            return;
        }
        List<ApprovalRequest> terminal = new ArrayList<>();
        for (ApprovalRequest r : requests.values()) {
            if (terminal(r.state)) {
                terminal.add(r);
            }
        }
        terminal.sort(Comparator
                .comparingLong((ApprovalRequest r) -> r.createdAt)
                .thenComparing(r -> r.id == null ? "" : r.id));
        for (ApprovalRequest r : terminal) {
            if (requests.size() <= limit) {
                break;
            }
            requests.remove(r.id);
        }
    }

    /** 是否为终态（已执行/失败/驳回/撤回/过期）。 */
    public static boolean terminal(String state) {
        return STATE_EXECUTED.equals(state) || STATE_FAILED.equals(state)
                || STATE_REJECTED.equals(state) || STATE_CANCELLED.equals(state)
                || STATE_EXPIRED.equals(state);
    }
}
