package com.inspur.beichen.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** 运维任务与节点能力的状态库存储（ops_tasks / ops_caps 表，任务以 JSON 列存储）。 */
@Repository
public class OpsStore {

    /** Agent 回传的任务执行结果。 */
    public record OpsResult(String commandId, String state, String message,
                            Map<String, String> data, String json, long at, long durationMs) {
    }

    /** 任务有效期（30 分钟），过期未领取或未完成将被标记为 expired。 */
    private static final long TASK_TTL_MS = 30 * 60 * 1000L;
    /** JSON 序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 状态库 JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** 任务 ID / 批次号自增计数器（以当前毫秒为起点）。 */
    private final AtomicLong counter = new AtomicLong(System.currentTimeMillis());
    /** 文件分发内容存储（可空）。 */
    private OpsFileStore files;

    /** 创建 OpsStore 实例，接收JdbcTemplate。 */
    public OpsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 注入文件分发的内容存储（领取 file.push 任务时注入内容，淘汰时判断引用是否在用）。 */
    public void setFileStore(OpsFileStore files) {
        this.files = files;
    }

    /** 创建任务（无批次、无文件快照）。 */
    public OpsTask create(String node, String kind, Map<String, String> params,
                          String operator, String operatorIP, String reason) {
        return create(node, kind, params, operator, operatorIP, reason, "", null);
    }

    /** 创建任务（指定批次、无文件快照）。 */
    public OpsTask create(String node, String kind, Map<String, String> params,
                          String operator, String operatorIP, String reason, String batchId) {
        return create(node, kind, params, operator, operatorIP, reason, batchId, null);
    }

    /** 创建并保存任务：生成 ID 与过期时间，初始状态 queued。 */
    public OpsTask create(String node, String kind, Map<String, String> params,
                          String operator, String operatorIP, String reason, String batchId,
                          OpsFileRecord file) {
        long now = System.currentTimeMillis();
        OpsTask t = new OpsTask();
        t.id = String.valueOf(counter.incrementAndGet());
        t.batchId = batchId;
        t.node = node;
        t.kind = kind;
        t.params = params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params);
        t.createdAt = now;
        t.expireAt = now + TASK_TTL_MS;
        t.state = OpsState.QUEUED;
        t.operator = operator;
        t.operatorIP = operatorIP;
        t.reason = reason;
        t.file = file;
        save(t);
        return t;
    }

    /** 生成新的批次 ID。 */
    public String nextBatchId() {
        return "b" + System.currentTimeMillis() + "-" + counter.incrementAndGet();
    }

    /** 按 ID 读取任务，不存在返回 null。 */
    public OpsTask get(String id) {
        try {
            String json = jdbc.queryForObject("SELECT task_json FROM ops_tasks WHERE id = ?", String.class, id);
            return OM.readValue(json, OpsTask.class);
        } catch (EmptyResultDataAccessException e) {
            return null;
        } catch (Exception e) {
            throw new IllegalStateException("读取操作任务失败", e);
        }
    }

    /** 按节点与状态查询任务列表（默认最多 100 条）。 */
    public List<OpsTask> list(int limit, String node, String state) {
        return list(limit, node, state, null, null);
    }

    /** 按节点、状态、类型、批次组合条件查询任务（按创建时间倒序，limit 限制在 1..500）。 */
    public List<OpsTask> list(int limit, String node, String state, String kind, String batchId) {
        StringBuilder sql = new StringBuilder("SELECT task_json FROM ops_tasks WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (node != null && !node.isBlank()) {
            sql.append(" AND node = ?");
            args.add(node);
        }
        if (state != null && !state.isBlank()) {
            sql.append(" AND state = ?");
            args.add(state);
        }
        if (kind != null && !kind.isBlank()) {
            sql.append(" AND kind = ?");
            args.add(kind);
        }
        if (batchId != null && !batchId.isBlank()) {
            sql.append(" AND batch_id = ?");
            args.add(batchId);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500)));
        List<String> rows = jdbc.queryForList(sql.toString(), String.class, args.toArray());
        List<OpsTask> out = new ArrayList<>();
        for (String json : rows) {
            try {
                out.add(OM.readValue(json, OpsTask.class));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * 为节点领取一条最早创建的排队任务（仅限 kinds 内的动作）：先清理超时任务，
     * 再以乐观更新（WHERE state='queued'）标记为 delivered；file.push 任务在此时注入文件内容，
     * 注入失败则直接判为失败。
     */
    public OpsTask take(String node, List<String> kinds) {
        if (node == null || kinds == null || kinds.isEmpty()) {
            return null;
        }
        expireOverdue();
        String placeholders = String.join(",", Collections.nCopies(kinds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(node);
        args.addAll(kinds);
        List<String> rows = jdbc.queryForList(
                "SELECT task_json FROM ops_tasks WHERE node = ? AND state = 'queued' AND kind IN (" +
                        placeholders + ") ORDER BY created_at LIMIT 1",
                String.class, args.toArray());
        if (rows.isEmpty()) {
            return null;
        }
        OpsTask t;
        try {
            t = OM.readValue(rows.get(0), OpsTask.class);
        } catch (Exception e) {
            throw new IllegalStateException("领取操作任务失败", e);
        }
        long now = System.currentTimeMillis();
        if (t.expireAt > 0 && now > t.expireAt) {
            t.state = OpsState.EXPIRED;
            t.message = "任务超时未领取";
            save(t);
            return null;
        }
        t.state = OpsState.DELIVERED;
        t.deliveredAt = now;
        int updated;
        try {
            String json = OM.writeValueAsString(t);
            updated = jdbc.update(
                    "UPDATE ops_tasks SET state = 'delivered', task_json = ? WHERE id = ? AND state = 'queued'",
                    json, t.id);
        } catch (Exception e) {
            throw new IllegalStateException("领取操作任务失败", e);
        }
        if (updated == 0) {
            return null;
        }
        // file.push 的内容在领取时才注入（只进下发副本，不落任务存储）。
        // 注入失败必须让任务明确失败并带上原因，而不是下发一条没有内容的指令。
        if (OpsCatalog.FILE_PUSH.equals(t.kind)) {
            try {
                t.fileBlob = loadBlob(t.params == null ? null : t.params.get("fileId"));
            } catch (RuntimeException e) {
                failTask(t, e.getMessage());
                return null;
            }
        }
        return t;
    }

    /** 读取文件引用对应的内容并转为下发副本（Base64 编码）；缺失时抛出 IllegalStateException。 */
    private OpsFileBlob loadBlob(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException("指令缺少文件引用（fileId），无法下发");
        }
        if (files == null) {
            throw new IllegalStateException("服务端未启用操作文件存储，无法下发文件分发任务");
        }
        OpsFileStore.Content content = files.content(ref);
        if (content == null || content.record() == null) {
            throw new IllegalStateException("分发的文件内容已不存在（引用 " + ref
                    + " 可能已被清理），请重新上传后再下发");
        }
        return new OpsFileBlob(content.record().name(), content.record().size(),
                content.record().sha256(), Base64.getEncoder().encodeToString(content.data()));
    }

    /** 把一条任务直接判为失败（在领取阶段就发现无法下发时用）。 */
    private void failTask(OpsTask t, String message) {
        t.state = OpsState.FAILED;
        t.message = message;
        t.doneAt = System.currentTimeMillis();
        t.fileBlob = null;
        save(t);
    }

    /** 报告某个上传文件是否仍被未结束的任务引用（供 FileStore 淘汰保护使用）。 */
    public boolean fileRefInUse(String ref) {
        if (ref == null || ref.isBlank()) {
            return false;
        }
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT task_json FROM ops_tasks WHERE state IN ('queued','delivered','running')",
                    String.class);
            for (String json : rows) {
                try {
                    OpsTask t = OM.readValue(json, OpsTask.class);
                    if (t.params != null && ref.equals(t.params.get("fileId"))) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /** 应用 Agent 回传结果：更新状态、消息、数据与耗时；终态任务不再变更。 */
    public void applyResult(OpsResult res) {
        if (res == null || res.commandId() == null || res.commandId().isBlank()) {
            return;
        }
        OpsTask t = get(res.commandId());
        if (t == null || OpsState.terminal(t.state)) {
            return;
        }
        long now = System.currentTimeMillis();
        t.state = res.state() == null || res.state().isBlank() ? OpsState.RUNNING : res.state();
        if (res.message() != null) t.message = res.message();
        if (res.data() != null) t.data = res.data();
        if (res.json() != null) t.json = res.json();
        if (OpsState.RUNNING.equals(t.state)) {
            if (t.runningAt == 0) t.runningAt = now;
        } else if (OpsState.terminal(t.state)) {
            t.doneAt = now;
            if (t.runningAt > 0) t.durationMs = now - t.runningAt;
        }
        save(t);
    }

    /** 取消排队中的任务；非排队状态抛出 IllegalStateException。 */
    public OpsTask cancel(String id, String actor) {
        OpsTask t = get(id);
        if (t == null) {
            throw new IllegalArgumentException("任务不存在");
        }
        if (!OpsState.QUEUED.equals(t.state)) {
            throw new IllegalStateException("只有排队中的任务可以取消");
        }
        t.state = OpsState.CANCELLED;
        t.message = "操作者取消";
        t.operator = actor;
        t.doneAt = System.currentTimeMillis();
        save(t);
        return t;
    }

    /** 按 ID 删除任务记录。 */
    public void delete(String id) {
        jdbc.update("DELETE FROM ops_tasks WHERE id = ?", id);
    }

    /** 将已过期的未终态任务标记为 expired。 */
    public void expireOverdue() {
        long now = System.currentTimeMillis();
        for (OpsTask t : list(500, null, null)) {
            if (OpsState.terminal(t.state)) {
                continue;
            }
            if (t.expireAt > 0 && now > t.expireAt) {
                t.state = OpsState.EXPIRED;
                t.message = "任务超时未完成（Agent 未领取或执行未回执）";
                save(t);
            }
        }
    }

    /** 保存节点声明的支持动作列表。 */
    public void saveCaps(String node, List<String> kinds) {
        if (node == null || node.isBlank()) {
            return;
        }
        try {
            String json = OM.writeValueAsString(kinds == null ? List.of() : kinds);
            jdbc.update("""
                    INSERT INTO ops_caps(node, kinds) VALUES(?, ?)
                    ON DUPLICATE KEY UPDATE kinds=VALUES(kinds)
                    """, node, json);
        } catch (Exception e) {
            throw new IllegalStateException("保存 Agent 能力失败", e);
        }
    }

    /** 读取节点声明的支持动作列表；无记录或解析失败返回空列表。 */
    public List<String> caps(String node) {
        try {
            String json = jdbc.queryForObject("SELECT kinds FROM ops_caps WHERE node = ?", String.class, node);
            if (json == null || json.isBlank()) {
                return List.of();
            }
            return OM.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
        } catch (EmptyResultDataAccessException e) {
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 写入或更新任务记录（按 id 覆盖状态与 JSON 列）。 */
    public void save(OpsTask t) {
        try {
            String json = OM.writeValueAsString(t);
            jdbc.update("""
                    INSERT INTO ops_tasks(id, batch_id, node, kind, state, created_at, done_at, task_json)
                    VALUES(?,?,?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE state=VALUES(state), done_at=VALUES(done_at), task_json=VALUES(task_json)
                    """, t.id, t.batchId == null ? "" : t.batchId, t.node, t.kind, t.state,
                    t.createdAt, t.doneAt, json);
        } catch (Exception e) {
            throw new IllegalStateException("保存操作任务失败", e);
        }
    }
}
