package com.inspur.beichen.alert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 告警处置状态存储：写状态库 {@code alert_acks} 表，一次变更写一行。
 *
 * <p>与 Go 版同表同字段（{@code ack_key/rule/host/instance/starts_at/status/...}），
 * 两版可互相读写；告警列表的待处理视图按本表过滤，不污染时序库的 firing/resolved 序列。</p>
 */
public class AckStore {

    /** 评论为空；接口层映射为 400。 */
    public static class EmptyCommentException extends RuntimeException {
        /** 构造异常。 */
        public EmptyCommentException() {
            super("评论内容不能为空");
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(AckStore.class);

    /** 单条告警处置记录最多保留的评论条数。 */
    private static final int MAX_COMMENTS = 50;
    /** 单条评论的最大码点数。 */
    private static final int MAX_COMMENT_LENGTH = 2000;
    /** 建表 DDL（与 Go 版同表结构）。 */
    private static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS alert_acks ("
            + "ack_key VARCHAR(512) PRIMARY KEY,"
            + "rule VARCHAR(512) NOT NULL DEFAULT '',"
            + "host VARCHAR(255) NOT NULL DEFAULT '',"
            + "instance VARCHAR(1024) NOT NULL DEFAULT '',"
            + "starts_at BIGINT NOT NULL DEFAULT 0,"
            + "status VARCHAR(32) NOT NULL DEFAULT 'pending',"
            + "user_name VARCHAR(128) NOT NULL DEFAULT '',"
            + "assignee VARCHAR(128) NOT NULL DEFAULT '',"
            + "time_ms BIGINT NOT NULL DEFAULT 0,"
            + "ack_time_ms BIGINT NOT NULL DEFAULT 0,"
            + "close_time_ms BIGINT NOT NULL DEFAULT 0,"
            + "close_reason TEXT NOT NULL,"
            + "comments TEXT NOT NULL)";

    /** 查询/写入时使用的完整列名列表。 */
    private static final String COLUMNS = "ack_key, rule, host, instance, starts_at, status, "
            + "user_name, assignee, time_ms, ack_time_ms, close_time_ms, close_reason, comments";

    /** 状态库访问模板。 */
    private final JdbcTemplate jdbc;
    /** 评论列表 JSON 序列化器。 */
    private final ObjectMapper om = new ObjectMapper();

    /**
     * 构造存储并尝试自建表。
     *
     * @param jdbc 状态库 JdbcTemplate
     */
    public AckStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // 新增表由存储自建，避免升级时依赖外部迁移脚本；失败只告警，交给 SchemaGuard 兜底。
        try {
            jdbc.execute(CREATE_TABLE);
        } catch (RuntimeException e) {
            LOG.warn("创建 alert_acks 表失败（如状态库用户无建表权限，请手工建表）", e);
        }
    }

    /** 生成处置记录主键：rule|host|instance|startsAt。 */
    public static String key(String rule, String host, String instance, long startsAt) {
        return rule + "|" + host + "|" + instance + "|" + startsAt;
    }

    /** 认领：处理人默认本人；把记录从「已关闭」拉回处理中并清掉关闭信息。 */
    public synchronized AckInfo ack(String rule, String host, String instance, long startsAt,
                                    String actor, String assignee, String comment) {
        String target = assignee == null || assignee.isBlank() ? actor : assignee.trim();
        return update(rule, host, instance, startsAt, actor, info -> {
            info.status = AckInfo.STATUS_ACK;
            info.assignee = target;
            if (info.ackTime == 0) {
                info.ackTime = System.currentTimeMillis();
            }
            info.closeReason = "";
            info.closeTime = 0;
        }, comment);
    }

    /** 关闭告警（不带评论的便捷重载）。 */
    public AckInfo close(String rule, String host, String instance, long startsAt,
                         String actor, String reason) {
        return close(rule, host, instance, startsAt, actor, reason, "");
    }

    /** 关闭：记录原因与关闭时间。 */
    public synchronized AckInfo close(String rule, String host, String instance, long startsAt,
                                      String actor, String reason, String comment) {
        return update(rule, host, instance, startsAt, actor, info -> {
            info.status = AckInfo.STATUS_CLOSED;
            info.closeReason = reason == null ? "" : reason.trim();
            info.closeTime = System.currentTimeMillis();
        }, comment);
    }

    /** 重新打开告警（不带评论的便捷重载）。 */
    public AckInfo reopen(String rule, String host, String instance, long startsAt, String actor) {
        return reopen(rule, host, instance, startsAt, actor, "");
    }

    /** 重新打开：回到待处理，清空处理人与关闭信息，保留评论与认领时间。 */
    public synchronized AckInfo reopen(String rule, String host, String instance, long startsAt,
                                       String actor, String comment) {
        return update(rule, host, instance, startsAt, actor, info -> {
            info.status = AckInfo.STATUS_PENDING;
            info.assignee = "";
            info.closeReason = "";
            info.closeTime = 0;
        }, comment);
    }

    /** 追加评论，不改变处置状态；空评论拒绝。 */
    public synchronized AckInfo comment(String rule, String host, String instance, long startsAt,
                                        String actor, String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) {
            throw new EmptyCommentException();
        }
        return update(rule, host, instance, startsAt, actor, info -> {
        }, value);
    }

    /** 按处置键查询单条记录，不存在时返回空 Optional。 */
    public synchronized Optional<AckInfo> get(String rule, String host, String instance,
                                              long startsAt) {
        try {
            AckInfo info = jdbc.queryForObject(
                    "SELECT " + COLUMNS + " FROM alert_acks WHERE ack_key = ?",
                    ROW_MAPPER, key(rule, host, instance, startsAt));
            return Optional.ofNullable(info);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /** 判断该告警是否已处置（认领或关闭）。 */
    public boolean isHandled(String rule, String host, String instance, long startsAt) {
        return get(rule, host, instance, startsAt).map(AckInfo::handled).orElse(false);
    }

    /**
     * 处置记录统计快照（保留策略与自监控使用）。
     *
     * @param total   总记录数
     * @param handled 已处置（已认领/已关闭/空状态旧记录）条数
     * @param oldest  最早一条记录的最后操作时间（毫秒）；无记录为 0
     */
    public record AckStats(int total, int handled, long oldest) {
    }

    /** 统计全部处置记录的总数、已处置数与最早操作时间。 */
    public synchronized AckStats stats() {
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM alert_acks", Integer.class);
        Integer handled = jdbc.queryForObject(
                "SELECT COUNT(*) FROM alert_acks WHERE status IN ('ack','closed','')", Integer.class);
        Long oldest = jdbc.queryForObject(
                "SELECT MIN(time_ms) FROM alert_acks WHERE time_ms > 0", Long.class);
        return new AckStats(total == null ? 0 : total, handled == null ? 0 : handled,
                oldest == null ? 0 : oldest);
    }

    /**
     * 删除「已处置（已认领或已关闭）」且最后操作时间早于 before 的记录，返回删除条数。
     * 待处理记录一律保留：它们仍需要人处理，不能因时间久远被静默清掉。
     */
    public synchronized int pruneHandled(long beforeMs) {
        if (beforeMs <= 0) {
            return 0;
        }
        return jdbc.update("DELETE FROM alert_acks WHERE status IN ('ack','closed','') AND time_ms < ?",
                beforeMs);
    }

    /** 全部处置记录快照，key 为 rule|host|instance|startsAt。 */
    public Map<String, AckInfo> map() {
        Map<String, AckInfo> out = new LinkedHashMap<>();
        for (AckInfo info : jdbc.query("SELECT " + COLUMNS + " FROM alert_acks", ROW_MAPPER)) {
            out.put(key(info.rule, info.host, info.instance, info.startsAt), info);
        }
        return out;
    }

    /**
     * 读取或新建处置记录，应用状态变更回调，追加评论并落库。
     *
     * @param fn      状态修改回调（作用于记录对象本身）
     * @param comment 本次操作附带的评论，空白则忽略
     * @return 更新后的处置记录
     */
    private AckInfo update(String rule, String host, String instance, long startsAt, String actor,
                           java.util.function.Consumer<AckInfo> fn, String comment) {
        AckInfo info = get(rule, host, instance, startsAt).orElseGet(() -> {
            AckInfo created = new AckInfo();
            created.rule = rule;
            created.host = host;
            created.instance = instance;
            created.startsAt = startsAt;
            created.status = AckInfo.STATUS_PENDING;
            return created;
        });
        fn.accept(info);
        info.user = actor == null ? "" : actor;
        info.time = System.currentTimeMillis();
        appendComment(info, actor, comment, info.time);
        save(info);
        return info;
    }

    /** 追加一条评论：按码点截断超长内容，超过上限时只保留最近的 MAX_COMMENTS 条。 */
    private void appendComment(AckInfo info, String actor, String comment, long now) {
        String text = comment == null ? "" : comment.trim();
        if (text.isEmpty()) {
            return;
        }
        if (text.codePointCount(0, text.length()) > MAX_COMMENT_LENGTH) {
            text = text.substring(0, text.offsetByCodePoints(0, MAX_COMMENT_LENGTH));
        }
        if (info.comments == null) {
            info.comments = new ArrayList<>();
        }
        info.comments.add(new Comment(actor == null ? "" : actor, text, now));
        if (info.comments.size() > MAX_COMMENTS) {
            info.comments = new ArrayList<>(
                    info.comments.subList(info.comments.size() - MAX_COMMENTS, info.comments.size()));
        }
    }

    /** 先更新，受影响行数为 0 时插入新行（upsert）。 */
    private void save(AckInfo info) {
        String ackKey = key(info.rule, info.host, info.instance, info.startsAt);
        String comments;
        try {
            comments = om.writeValueAsString(info.comments == null ? List.of() : info.comments);
        } catch (Exception e) {
            throw new IllegalStateException("编码告警处置评论失败", e);
        }
        int updated = jdbc.update("UPDATE alert_acks SET rule = ?, host = ?, instance = ?, "
                        + "starts_at = ?, status = ?, user_name = ?, assignee = ?, time_ms = ?, "
                        + "ack_time_ms = ?, close_time_ms = ?, close_reason = ?, comments = ? "
                        + "WHERE ack_key = ?",
                info.rule, info.host, info.instance, info.startsAt, info.status, info.user,
                info.assignee, info.time, info.ackTime, info.closeTime, info.closeReason,
                comments, ackKey);
        if (updated == 0) {
            jdbc.update("INSERT INTO alert_acks(" + COLUMNS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    ackKey, info.rule, info.host, info.instance, info.startsAt, info.status,
                    info.user, info.assignee, info.time, info.ackTime, info.closeTime,
                    info.closeReason, comments);
        }
    }

    /** 把查询结果行映射为处置记录；comments 列以 JSON 数组存储。 */
    private static final RowMapper<AckInfo> ROW_MAPPER = (rs, rowNum) -> {
        AckInfo info = new AckInfo();
        info.rule = rs.getString("rule");
        info.host = rs.getString("host");
        info.instance = rs.getString("instance");
        info.startsAt = rs.getLong("starts_at");
        info.status = rs.getString("status");
        info.user = rs.getString("user_name");
        info.assignee = rs.getString("assignee");
        info.time = rs.getLong("time_ms");
        info.ackTime = rs.getLong("ack_time_ms");
        info.closeTime = rs.getLong("close_time_ms");
        info.closeReason = rs.getString("close_reason");
        String comments = rs.getString("comments");
        if (comments != null && !comments.isBlank()) {
            try {
                info.comments = new ObjectMapper().readValue(comments,
                        new TypeReference<List<Comment>>() {
                        });
            } catch (Exception e) {
                throw new IllegalStateException("解析告警处置评论失败", e);
            }
        }
        return info;
    };
}
