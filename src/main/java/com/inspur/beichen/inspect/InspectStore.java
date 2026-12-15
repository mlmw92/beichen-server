package com.inspur.beichen.inspect;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置巡检的状态存储：巡检记录、差异项、配置快照与类型标杆。
 *
 * <p>记录与差异项在同一事务里落库：「有记录、没差异」会被读成「本次全部合规」，
 * 那比直接报错更糟。快照头与字段同理，不能出现「有头无字段」的半截数据。</p>
 */
@Repository
public class InspectStore {

    /** 默认记录条数。 */
    private static final int DEFAULT_RUN_LIMIT = 50;
    /** 默认差异项条数。 */
    private static final int DEFAULT_FINDING_LIMIT = 500;
    /** 默认快照条数。 */
    private static final int DEFAULT_SNAPSHOT_LIMIT = 50;

    /**
     * 巡检记录里的资产成员：用于受限用户按节点过滤历史记录。
     *
     * @param assetId   资产 ID
     * @param node      巡检时资产所在节点
     * @param baselined 是否首次建立基线
     * @param findings  该资产产生的差异数
     */
    public record RunMember(long assetId, String node, boolean baselined, int findings) {
    }

    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 创建 InspectStore 实例，接收JdbcTemplate。 */
    public InspectStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        ensureTables();
    }

    /** 存量库可能还没有巡检表；启动时不阻断主流程，逐表补齐。 */
    private void ensureTables() {
        for (String ddl : new String[]{
                """
                CREATE TABLE IF NOT EXISTS inspect_runs(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    scope VARCHAR(255) NOT NULL DEFAULT '',
                    actor VARCHAR(128) NOT NULL DEFAULT '',
                    started_at BIGINT NOT NULL,
                    assets INT NOT NULL DEFAULT 0,
                    baselined INT NOT NULL DEFAULT 0,
                    findings INT NOT NULL DEFAULT 0,
                    truncated TINYINT NOT NULL DEFAULT 0
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS inspect_run_members(
                    run_id BIGINT NOT NULL,
                    asset_id BIGINT NOT NULL,
                    node_at_run VARCHAR(255) NOT NULL DEFAULT '',
                    baselined TINYINT NOT NULL DEFAULT 0,
                    findings INT NOT NULL DEFAULT 0,
                    PRIMARY KEY(run_id, asset_id)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS inspect_findings(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id BIGINT NOT NULL,
                    asset_id BIGINT NOT NULL,
                    asset_type VARCHAR(64) NOT NULL DEFAULT '',
                    asset_key VARCHAR(255) NOT NULL DEFAULT '',
                    asset_name VARCHAR(255) NOT NULL DEFAULT '',
                    node VARCHAR(255) NOT NULL DEFAULT '',
                    field VARCHAR(128) NOT NULL DEFAULT '',
                    kind VARCHAR(64) NOT NULL,
                    level VARCHAR(32) NOT NULL DEFAULT '',
                    expected TEXT NOT NULL,
                    actual TEXT NOT NULL,
                    at BIGINT NOT NULL,
                    baseline_asset_id BIGINT NOT NULL DEFAULT 0
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS snapshots(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    asset_id BIGINT NOT NULL,
                    taken_at BIGINT NOT NULL
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS snapshot_fields(
                    snapshot_id BIGINT NOT NULL,
                    `key` VARCHAR(128) NOT NULL,
                    `value` TEXT NOT NULL,
                    PRIMARY KEY(snapshot_id, `key`)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS inspect_baselines(
                    type_key VARCHAR(64) PRIMARY KEY,
                    asset_id BIGINT NOT NULL,
                    asset_key VARCHAR(255) NOT NULL DEFAULT '',
                    snapshot_id BIGINT NOT NULL,
                    set_by VARCHAR(128) NOT NULL DEFAULT '',
                    set_at BIGINT NOT NULL
                )
                """}) {
            try {
                jdbc.execute(ddl);
            } catch (RuntimeException ignored) {
                // 只读/受限库不应阻断启动；巡检能力会降级为空结果。
            }
        }
    }

    /** 在同一事务里写入巡检记录、资产成员与全部差异项，返回记录主键。 */
    public long createRun(InspectRun run, List<RunMember> members, List<InspectFinding> findings) {
        return jdbc.execute((ConnectionCallback<Long>) con -> {
            boolean autoCommit = con.getAutoCommit();
            con.setAutoCommit(false);
            try {
                long runId;
                try (PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO inspect_runs(scope, actor, started_at, assets, baselined, findings, truncated)
                        VALUES(?,?,?,?,?,?,?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, run.scope());
                    ps.setString(2, run.actor());
                    ps.setLong(3, run.startedAt());
                    ps.setInt(4, run.assets());
                    ps.setInt(5, run.baselined());
                    ps.setInt(6, run.findings());
                    ps.setInt(7, run.truncated() ? 1 : 0);
                    ps.executeUpdate();
                    runId = generatedKey(ps);
                }
                try (PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO inspect_run_members(run_id, asset_id, node_at_run, baselined, findings)
                        VALUES(?,?,?,?,?)
                        """)) {
                    for (RunMember m : members) {
                        ps.setLong(1, runId);
                        ps.setLong(2, m.assetId());
                        ps.setString(3, m.node() == null ? "" : m.node());
                        ps.setInt(4, m.baselined() ? 1 : 0);
                        ps.setInt(5, m.findings());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                try (PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO inspect_findings(run_id, asset_id, asset_type, asset_key, asset_name,
                                                     node, field, kind, level, expected, actual, at,
                                                     baseline_asset_id)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """)) {
                    for (InspectFinding f : findings) {
                        ps.setLong(1, runId);
                        ps.setLong(2, f.assetId());
                        ps.setString(3, f.assetType());
                        ps.setString(4, f.assetKey());
                        ps.setString(5, f.assetName());
                        ps.setString(6, f.node());
                        ps.setString(7, f.field());
                        ps.setString(8, f.kind());
                        ps.setString(9, f.level());
                        ps.setString(10, f.expected());
                        ps.setString(11, f.actual());
                        ps.setLong(12, f.at());
                        ps.setLong(13, f.baselineAssetId());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                con.commit();
                return runId;
            } catch (Exception e) {
                con.rollback();
                throw new IllegalStateException("写入巡检记录失败", e);
            } finally {
                con.setAutoCommit(autoCommit);
            }
        });
    }

    /** 读取 INSERT 返回的自增主键。 */
    private static long generatedKey(PreparedStatement ps) throws java.sql.SQLException {
        try (java.sql.ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                return keys.getLong(1);
            }
        }
        throw new IllegalStateException("写入巡检记录失败：未取得主键");
    }

    /** 巡检记录列表（时间倒序）。{@code allowedNodes} 为 null 表示不按节点过滤。 */
    public List<InspectRun> runs(int limit, List<String> allowedNodes) {
        int n = limit <= 0 ? DEFAULT_RUN_LIMIT : Math.min(limit, 500);
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.scope, r.actor, r.started_at, r.assets, r.baselined, r.findings, r.truncated
                FROM inspect_runs r WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        if (allowedNodes != null) {
            if (allowedNodes.isEmpty()) {
                return List.of();
            }
            sql.append(" AND EXISTS (SELECT 1 FROM inspect_run_members m WHERE m.run_id=r.id AND m.node_at_run IN (")
                    .append(placeholders(allowedNodes.size())).append("))");
            args.addAll(allowedNodes);
        }
        sql.append(" ORDER BY r.started_at DESC, r.id DESC LIMIT ?");
        args.add(n);
        return jdbc.query(sql.toString(), (rs, i) -> new InspectRun(
                rs.getLong("id"), rs.getString("scope"), rs.getString("actor"),
                rs.getLong("started_at"), rs.getInt("assets"), rs.getInt("baselined"),
                rs.getInt("findings"), rs.getInt("truncated") != 0), args.toArray());
    }

    /** 巡检记录是否存在且对调用者可见（受限用户按成员节点判定）。 */
    public boolean runExists(long runId, List<String> allowedNodes) {
        if (allowedNodes != null && allowedNodes.isEmpty()) {
            return false;
        }
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM inspect_runs r WHERE r.id=?");
        List<Object> args = new ArrayList<>();
        args.add(runId);
        if (allowedNodes != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM inspect_run_members m WHERE m.run_id=r.id AND m.node_at_run IN (")
                    .append(placeholders(allowedNodes.size())).append("))");
            args.addAll(allowedNodes);
        }
        Integer count = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return count != null && count > 0;
    }

    /** 某次巡检的差异项：严重级别高的排前面，同级按资产与字段稳定排序。 */
    public List<InspectFinding> findings(long runId, int limit) {
        int n = limit <= 0 ? DEFAULT_FINDING_LIMIT : Math.min(limit, 2000);
        return jdbc.query("""
                SELECT id, run_id, asset_id, asset_type, asset_key, asset_name, node, field,
                       kind, level, expected, actual, at, baseline_asset_id
                FROM inspect_findings WHERE run_id=?
                ORDER BY CASE level WHEN 'critical' THEN 0 WHEN 'warning' THEN 1 ELSE 2 END,
                         asset_type, asset_key, field
                LIMIT ?
                """, (rs, i) -> new InspectFinding(
                rs.getLong("id"), rs.getLong("run_id"), rs.getLong("asset_id"),
                rs.getString("asset_type"), rs.getString("asset_key"), rs.getString("asset_name"),
                rs.getString("node"), rs.getString("field"), rs.getString("kind"),
                rs.getString("level"), rs.getString("expected"), rs.getString("actual"),
                rs.getLong("at"), rs.getLong("baseline_asset_id")), runId, n);
    }

    /**
     * 报告侧按节点可见的差异项结果：visible=false 表示该记录对当前范围不可见。
     *
     * @param findings 可见差异项
     * @param visible  记录是否对当前范围可见
     */
    public record FindingsResult(List<InspectFinding> findings, boolean visible) {
    }

    /** 成员节点表达式：优先取资产当前节点，资产已删除时回退到巡检时的节点快照。 */
    private static String memberNodeExpr(String assetAlias) {
        return "COALESCE(" + assetAlias + ".node, m.node_at_run)";
    }

    /**
     * 报告所需的巡检记录列表：按可见成员节点过滤，并只对可见成员重新聚合计数与差异项。
     * {@code nodes == null} 表示不按节点过滤（与 runs 相同口径）；空列表返回空。
     */
    public List<InspectRun> runsInNodes(int limit, List<String> nodes) {
        if (nodes == null) {
            return runs(limit, null);
        }
        if (nodes.isEmpty()) {
            return List.of();
        }
        int n = limit <= 0 ? DEFAULT_RUN_LIMIT : Math.min(limit, 500);
        String in = placeholders(nodes.size());
        List<Object> runArgs = new ArrayList<>(nodes);
        runArgs.add(n);
        List<InspectRun> heads = jdbc.query(
                "SELECT r.id, r.actor, r.started_at, r.truncated"
                        + " FROM inspect_runs r"
                        + " WHERE EXISTS (SELECT 1 FROM inspect_run_members m"
                        + " LEFT JOIN assets a ON a.id=m.asset_id"
                        + " WHERE m.run_id=r.id AND COALESCE(a.node, m.node_at_run) IN (" + in + "))"
                        + " ORDER BY r.started_at DESC, r.id DESC LIMIT ?",
                (rs, i) -> new InspectRun(rs.getLong("id"), "scope:mine",
                        rs.getString("actor"), rs.getLong("started_at"), 0, 0, 0,
                        rs.getInt("truncated") != 0), runArgs.toArray());
        List<InspectRun> out = new ArrayList<>(heads.size());
        for (InspectRun head : heads) {
            List<Object> memberArgs = new ArrayList<>();
            memberArgs.add(head.id());
            memberArgs.addAll(nodes);
            int[] agg = jdbc.query(
                    "SELECT COUNT(*), COALESCE(SUM(m.baselined), 0)"
                            + " FROM inspect_run_members m LEFT JOIN assets a ON a.id=m.asset_id"
                            + " WHERE m.run_id=? AND " + memberNodeExpr("a") + " IN (" + in + ")",
                    rs -> rs.next() ? new int[]{rs.getInt(1), rs.getInt(2)} : new int[]{0, 0},
                    memberArgs.toArray());
            int assets = agg.length > 0 ? agg[0] : 0;
            int baselined = agg.length > 1 ? agg[1] : 0;
            List<Object> findArgs = new ArrayList<>();
            findArgs.add(head.id());
            findArgs.addAll(nodes);
            findArgs.addAll(nodes);
            Integer findings = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM inspect_findings f"
                            + " JOIN inspect_run_members m ON m.run_id=f.run_id AND m.asset_id=f.asset_id"
                            + " LEFT JOIN assets a ON a.id=m.asset_id"
                            + " WHERE f.run_id=? AND " + memberNodeExpr("a") + " IN (" + in + ")"
                            + " AND (f.kind<>'deviation' OR EXISTS ("
                            + " SELECT 1 FROM assets ba WHERE ba.id=f.baseline_asset_id AND ba.node IN (" + in + ")))",
                    Integer.class, findArgs.toArray());
            out.add(new InspectRun(head.id(), "scope:mine", head.actor(), head.startedAt(),
                    assets, baselined, findings == null ? 0 : findings, head.truncated()));
        }
        return out;
    }

    /**
     * 按节点可见范围查询某次巡检的差异项；{@code nodes == null} 不限制范围（仅要求记录存在）。
     */
    public FindingsResult findingsInNodes(long runId, int limit, List<String> nodes) {
        if (nodes == null) {
            if (!runExists(runId, null)) {
                return new FindingsResult(List.of(), false);
            }
            return new FindingsResult(findings(runId, limit), true);
        }
        if (nodes.isEmpty()) {
            return new FindingsResult(List.of(), false);
        }
        String in = placeholders(nodes.size());
        List<Object> visArgs = new ArrayList<>();
        visArgs.add(runId);
        visArgs.addAll(nodes);
        Integer visible = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inspect_run_members m LEFT JOIN assets a ON a.id=m.asset_id"
                        + " WHERE m.run_id=? AND " + memberNodeExpr("a") + " IN (" + in + ")",
                Integer.class, visArgs.toArray());
        if (visible == null || visible == 0) {
            return new FindingsResult(List.of(), false);
        }
        int n = limit <= 0 ? DEFAULT_FINDING_LIMIT : Math.min(limit, 2000);
        List<Object> args = new ArrayList<>();
        args.add(runId);
        args.addAll(nodes);
        args.addAll(nodes);
        args.add(n);
        List<InspectFinding> out = jdbc.query(
                "SELECT f.id, f.run_id, f.asset_id, f.asset_type, f.asset_key, f.asset_name, f.node,"
                        + " f.field, f.kind, f.level, f.expected, f.actual, f.at, f.baseline_asset_id"
                        + " FROM inspect_findings f"
                        + " JOIN inspect_run_members m ON m.run_id=f.run_id AND m.asset_id=f.asset_id"
                        + " LEFT JOIN assets a ON a.id=m.asset_id"
                        + " WHERE f.run_id=? AND COALESCE(a.node, m.node_at_run) IN (" + in + ")"
                        + " AND (f.kind<>'deviation' OR EXISTS ("
                        + " SELECT 1 FROM assets ba WHERE ba.id=f.baseline_asset_id AND ba.node IN (" + in + ")))"
                        + " ORDER BY CASE f.level WHEN 'critical' THEN 0 WHEN 'warning' THEN 1 ELSE 2 END,"
                        + " f.asset_type, f.asset_key, f.field"
                        + " LIMIT ?",
                (rs, i) -> new InspectFinding(
                        rs.getLong("id"), rs.getLong("run_id"), rs.getLong("asset_id"),
                        rs.getString("asset_type"), rs.getString("asset_key"), rs.getString("asset_name"),
                        rs.getString("node"), rs.getString("field"), rs.getString("kind"),
                        rs.getString("level"), rs.getString("expected"), rs.getString("actual"),
                        rs.getLong("at"), rs.getLong("baseline_asset_id")), args.toArray());
        return new FindingsResult(out, true);
    }

    /** 同一事务写入快照头与字段，返回快照主键。 */
    public long recordSnapshot(long assetId, long takenAt, Map<String, String> fields) {
        return jdbc.execute((ConnectionCallback<Long>) con -> {
            boolean autoCommit = con.getAutoCommit();
            con.setAutoCommit(false);
            try {
                long id;
                try (PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO snapshots(asset_id, taken_at) VALUES(?,?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, assetId);
                    ps.setLong(2, takenAt);
                    ps.executeUpdate();
                    id = generatedKey(ps);
                }
                try (PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO snapshot_fields(snapshot_id, `key`, `value`) VALUES(?,?,?)")) {
                    for (Map.Entry<String, String> e : fields.entrySet()) {
                        ps.setLong(1, id);
                        ps.setString(2, e.getKey());
                        ps.setString(3, e.getValue() == null ? "" : e.getValue());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                con.commit();
                return id;
            } catch (Exception e) {
                con.rollback();
                throw new IllegalStateException("写入配置快照失败", e);
            } finally {
                con.setAutoCommit(autoCommit);
            }
        });
    }

    /** 资产最近一份快照（含字段）；还没有快照时返回 null。 */
    public Snapshot latestSnapshot(long assetId) {
        List<Snapshot> found = jdbc.query("""
                SELECT id, asset_id, taken_at FROM snapshots
                WHERE asset_id=? ORDER BY taken_at DESC, id DESC LIMIT 1
                """, (rs, i) -> new Snapshot(rs.getLong("id"), rs.getLong("asset_id"),
                rs.getLong("taken_at"), null), assetId);
        if (found.isEmpty()) {
            return null;
        }
        Snapshot head = found.get(0);
        return new Snapshot(head.id(), head.assetId(), head.takenAt(), snapshotFields(head.id()));
    }

    /** 读取快照字段映射（按 key 排序）。 */
    public Map<String, String> snapshotFields(long snapshotId) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT `key`, `value` FROM snapshot_fields WHERE snapshot_id=? ORDER BY `key`",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, snapshotId);
        return out;
    }

    /** 某资产的配置快照头（时间倒序，不含字段）。 */
    public List<Snapshot> snapshots(long assetId, int limit) {
        int n = limit <= 0 ? DEFAULT_SNAPSHOT_LIMIT : Math.min(limit, 200);
        return jdbc.query("""
                SELECT id, asset_id, taken_at FROM snapshots
                WHERE asset_id=? ORDER BY taken_at DESC, id DESC LIMIT ?
                """, (rs, i) -> new Snapshot(rs.getLong("id"), rs.getLong("asset_id"),
                rs.getLong("taken_at"), null), assetId, n);
    }

    /** 查询某资产类型的基线，无则返回 null。 */
    public Baseline baselineForType(String typeKey) {
        try {
            return jdbc.queryForObject("""
                    SELECT type_key, asset_id, asset_key, snapshot_id, set_by, set_at
                    FROM inspect_baselines WHERE type_key=?
                    """, (rs, i) -> new Baseline(rs.getString("type_key"), rs.getLong("asset_id"),
                    rs.getString("asset_key"), rs.getLong("snapshot_id"),
                    rs.getString("set_by"), rs.getLong("set_at")), typeKey);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    /** 同类型只保留一个标杆。 */
    public void setBaseline(Baseline b) {
        jdbc.update("""
                INSERT INTO inspect_baselines(type_key, asset_id, asset_key, snapshot_id, set_by, set_at)
                VALUES(?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE asset_id=VALUES(asset_id), asset_key=VALUES(asset_key),
                    snapshot_id=VALUES(snapshot_id), set_by=VALUES(set_by), set_at=VALUES(set_at)
                """, b.typeKey(), b.assetId(), b.assetKey(), b.snapshotId(), b.setBy(), b.setAt());
    }

    /** 清除某资产类型的标杆；本来没有也视为成功（幂等）。 */
    public void clearBaseline(String typeKey) {
        jdbc.update("DELETE FROM inspect_baselines WHERE type_key=?", typeKey);
    }

    /** 列出全部基线（按类型排序）。 */
    public List<Baseline> baselines() {
        return jdbc.query("""
                SELECT type_key, asset_id, asset_key, snapshot_id, set_by, set_at
                FROM inspect_baselines ORDER BY type_key
                """, (rs, i) -> new Baseline(rs.getString("type_key"), rs.getLong("asset_id"),
                rs.getString("asset_key"), rs.getLong("snapshot_id"),
                rs.getString("set_by"), rs.getLong("set_at")));
    }

    /** 生成 n 个逗号分隔的 JDBC 占位符。 */
    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }
}
