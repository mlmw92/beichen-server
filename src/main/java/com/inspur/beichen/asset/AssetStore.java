package com.inspur.beichen.asset;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.*;

/** 资产台账存储：资产/属性/忽略/变更/关系表及报告聚合查询。 */
@Repository
public class AssetStore {

    /** 内置类型：主机。 */
    public static final String TYPE_HOST = "host";
    /** 内置类型：中间件实例。 */
    public static final String TYPE_MIDDLEWARE = "middleware-instance";

    /** 状态库 JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 创建 AssetStore 实例，接收JdbcTemplate。 */
    public AssetStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        ensureTypes();
        ensureImpactTables();
    }

    /** 存量库可能还没有告警影响面所需的表；启动时不阻断主流程，逐表补齐。 */
    private void ensureImpactTables() {
        for (String ddl : new String[]{
                """
                CREATE TABLE IF NOT EXISTS asset_changes(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    asset_id BIGINT NOT NULL,
                    field VARCHAR(128) NOT NULL,
                    old_value TEXT NOT NULL,
                    new_value TEXT NOT NULL,
                    source VARCHAR(32) NOT NULL DEFAULT '',
                    actor VARCHAR(128) NOT NULL DEFAULT '',
                    kind VARCHAR(64) NOT NULL DEFAULT '',
                    at BIGINT NOT NULL,
                    request_id VARCHAR(64) NOT NULL DEFAULT ''
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS asset_links(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    from_id BIGINT NOT NULL,
                    to_id BIGINT NOT NULL,
                    kind VARCHAR(64) NOT NULL,
                    source VARCHAR(32) NOT NULL DEFAULT 'discovery',
                    created_at BIGINT NOT NULL,
                    UNIQUE(from_id, to_id, kind)
                )
                """}) {
            try {
                jdbc.execute(ddl);
            } catch (RuntimeException ignored) {
                // 只读/受限库不应阻断启动；影响面能力会降级为空结果。
            }
        }
    }

    /** 补齐内置资产类型记录（存在则更新标题）。 */
    private void ensureTypes() {
        try {
            for (String[] t : new String[][]{
                    {TYPE_HOST, "主机"}, {TYPE_MIDDLEWARE, "中间件实例"}}) {
                jdbc.update("""
                        INSERT INTO asset_types(`key`, title, builtin, `schema`) VALUES(?,?,1,'{}')
                        ON DUPLICATE KEY UPDATE title=VALUES(title)
                        """, t[0], t[1]);
            }
        } catch (RuntimeException ignored) {
            // 只读/受限库不应阻断启动；资产能力会降级
        }
    }

    /**
     * 按（类型 + 自然键）新增或更新采集发现的资产：记录名称/节点/属性变化到变更表，
     * 人工来源的属性不被覆盖；首次创建写入一条 initial 变更并更新 last_seen_at。
     */
    public Asset upsertDiscovered(String typeKey, String naturalKey, String name, String node,
                                  Map<String, String> attrs) {
        long now = System.currentTimeMillis();
        Long id = findId(typeKey, naturalKey);
        boolean created = id == null;
        Asset current = created ? null : get(id);
        Map<String, String> before = current == null || current.attrs == null
                ? Map.of() : current.attrs;
        if (created) {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO assets(type_key, natural_key, name, node, created_at, updated_at)
                        VALUES(?,?,?,?,?,?)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, typeKey);
                ps.setString(2, naturalKey);
                ps.setString(3, name == null ? "" : name);
                ps.setString(4, node == null ? "" : node);
                ps.setLong(5, now);
                ps.setLong(6, now);
                return ps;
            }, kh);
            Number key = kh.getKey();
            id = key == null ? findId(typeKey, naturalKey) : key.longValue();
        } else {
            String nextName = name == null ? "" : name;
            String nextNode = node == null ? "" : node;
            if (!sameValue(current.name, nextName)) {
                appendChange(id, "name", current.name, nextName, "discovery", "", "update", now);
            }
            if (!sameValue(current.node, nextNode)) {
                appendChange(id, "node", current.node, nextNode, "discovery", "", "update", now);
            }
            jdbc.update("UPDATE assets SET name=?, node=?, updated_at=? WHERE id=?",
                    nextName, nextNode, now, id);
        }
        if (id == null) {
            return null;
        }
        if (attrs != null) {
            for (Map.Entry<String, String> e : attrs.entrySet()) {
                String old = before.get(e.getKey());
                String value = e.getValue() == null ? "" : e.getValue();
                if (old != null && sameValue(old, value)) {
                    continue;
                }
                if (upsertAttr(id, e.getKey(), value, "discovery", now) && !created) {
                    appendChange(id, e.getKey(), old == null ? "" : old, value,
                            "discovery", "", "update", now);
                }
            }
        }
        if (created) {
            // 建档记录只写一条：首次导入不产生逐字段变更噪声。
            appendChange(id, "asset", "", naturalKey, "discovery", "", "initial", now);
        }
        jdbc.update("""
                INSERT INTO asset_seen(asset_id, last_seen_at) VALUES(?,?)
                ON DUPLICATE KEY UPDATE last_seen_at=VALUES(last_seen_at)
                """, id, now);
        return get(id);
    }

    /** 写入一条资产变更记录；影响面的「近期变更」依赖它。 */
    private void appendChange(long assetId, String field, String oldValue, String newValue,
                              String source, String actor, String kind, long at) {
        jdbc.update("""
                INSERT INTO asset_changes(asset_id, field, old_value, new_value, source, actor, kind, at, request_id)
                VALUES(?,?,?,?,?,?,?,?,'')
                """, assetId, field, oldValue == null ? "" : oldValue,
                newValue == null ? "" : newValue, source, actor, kind, at);
    }

    /** 值比较口径与巡检一致：忽略首尾空白与大小写。 */
    private static boolean sameValue(String a, String b) {
        return (a == null ? "" : a.trim()).equalsIgnoreCase(b == null ? "" : b.trim());
    }

    /** 建立采集发现的关系；重复建立幂等，人工关系不被降级。 */
    public void linkDiscovered(long fromId, long toId, String kind) {
        jdbc.update("""
                INSERT INTO asset_links(from_id, to_id, kind, source, created_at)
                VALUES(?,?,?,'discovery',?)
                ON DUPLICATE KEY UPDATE source=source
                """, fromId, toId, kind, System.currentTimeMillis());
    }

    /** 写入属性；若同 key 已有人工来源属性则不覆盖并返回 false。 */
    private boolean upsertAttr(long assetId, String key, String value, String source, long now) {
        String existingSource = null;
        try {
            existingSource = jdbc.queryForObject(
                    "SELECT source FROM asset_attrs WHERE asset_id=? AND `key`=? AND source='manual'",
                    String.class, assetId, key);
        } catch (EmptyResultDataAccessException ignored) {
        }
        if ("manual".equals(existingSource)) {
            return false;
        }
        jdbc.update("""
                INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by)
                VALUES(?,?,?,?,?,'')
                ON DUPLICATE KEY UPDATE `value`=VALUES(`value`), updated_at=VALUES(updated_at)
                """, assetId, key, value == null ? "" : value, source, now);
        return true;
    }

    /** 按类型与自然键查找资产 ID，不存在返回 null。 */
    public Long findId(String typeKey, String naturalKey) {
        try {
            return jdbc.queryForObject("SELECT id FROM assets WHERE type_key=? AND natural_key=?",
                    Long.class, typeKey, naturalKey);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    /** 按 ID 读取资产（含属性、忽略状态与最近发现时间），不存在返回 null。 */
    public Asset get(long id) {
        try {
            Asset a = jdbc.queryForObject("""
                    SELECT id, type_key, natural_key, name, node, created_at, updated_at
                    FROM assets WHERE id=?
                    """, (rs, i) -> {
                Asset x = new Asset();
                x.id = rs.getLong("id");
                x.typeKey = rs.getString("type_key");
                x.naturalKey = rs.getString("natural_key");
                x.name = rs.getString("name");
                x.node = rs.getString("node");
                x.createdAt = rs.getLong("created_at");
                x.updatedAt = rs.getLong("updated_at");
                return x;
            }, id);
            if (a == null) return null;
            a.attrs = attrs(id);
            jdbc.query("SELECT reason FROM asset_ignored WHERE asset_id=?", rs -> {
                a.ignored = true;
                a.ignoreReason = rs.getString(1);
            }, id);
            try {
                a.lastSeenAt = jdbc.queryForObject("SELECT last_seen_at FROM asset_seen WHERE asset_id=?", Long.class, id);
            } catch (EmptyResultDataAccessException ignored) {
            }
            return a;
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    /** 读取资产全部属性（按 key 排序）。 */
    public Map<String, String> attrs(long id) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT `key`, `value` FROM asset_attrs WHERE asset_id=? ORDER BY `key`",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, id);
        return out;
    }

    /** 按类型/节点查询资产（按更新时间倒序，limit 限制在 1..1000，默认排除已忽略）。 */
    public List<Asset> list(String typeKey, String node, int limit, boolean includeIgnored) {
        StringBuilder sql = new StringBuilder("""
                SELECT a.id FROM assets a
                LEFT JOIN asset_ignored i ON i.asset_id=a.id
                WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        if (typeKey != null && !typeKey.isBlank()) {
            sql.append(" AND a.type_key=?");
            args.add(typeKey);
        }
        if (node != null && !node.isBlank()) {
            sql.append(" AND a.node=?");
            args.add(node);
        }
        if (!includeIgnored) {
            sql.append(" AND i.asset_id IS NULL");
        }
        sql.append(" ORDER BY a.updated_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit <= 0 ? 200 : limit, 1000)));
        List<Long> ids = jdbc.queryForList(sql.toString(), Long.class, args.toArray());
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) out.add(a);
        }
        return out;
    }

    /**
     * 巡检用的资产清单：类型 / 节点 / 关键词（同时匹配名称、自然键与属性值），
     * 默认隐藏已忽略资产。{@code allowedNodes} 为 null 表示不按节点过滤，空列表表示无可见资产。
     */
    public List<Asset> listForInspect(String typeKey, String node, String keyword,
                                      List<String> allowedNodes, int limit) {
        if (allowedNodes != null && allowedNodes.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT a.id FROM assets a
                LEFT JOIN asset_ignored i ON i.asset_id=a.id
                WHERE i.asset_id IS NULL
                """);
        List<Object> args = new ArrayList<>();
        if (typeKey != null && !typeKey.isBlank()) {
            sql.append(" AND a.type_key=?");
            args.add(typeKey.trim());
        }
        if (node != null && !node.isBlank()) {
            sql.append(" AND a.node=?");
            args.add(node.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.trim() + "%";
            sql.append("""
                     AND (a.natural_key LIKE ? OR a.name LIKE ?
                          OR EXISTS (SELECT 1 FROM asset_attrs v WHERE v.asset_id=a.id AND v.`value` LIKE ?))
                    """);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (allowedNodes != null) {
            sql.append(" AND a.node IN (");
            for (int i = 0; i < allowedNodes.size(); i++) {
                sql.append(i == 0 ? "?" : ",?");
                args.add(allowedNodes.get(i));
            }
            sql.append(")");
        }
        sql.append(" ORDER BY a.updated_at DESC, a.id DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit <= 0 ? 200 : limit, 5001)));
        List<Long> ids = jdbc.queryForList(sql.toString(), Long.class, args.toArray());
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** 按类型统计未忽略资产数量。 */
    public Map<String, Long> summary() {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT a.type_key, COUNT(*) AS n FROM assets a
                LEFT JOIN asset_ignored i ON i.asset_id=a.id
                WHERE i.asset_id IS NULL GROUP BY a.type_key ORDER BY a.type_key
                """, rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    /** 忽略资产（重复忽略则更新原因与操作者）。 */
    public void ignore(long id, String reason, String actor) {
        jdbc.update("""
                INSERT INTO asset_ignored(asset_id, reason, ignored_by, ignored_at) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE reason=VALUES(reason), ignored_by=VALUES(ignored_by), ignored_at=VALUES(ignored_at)
                """, id, reason == null ? "" : reason, actor == null ? "" : actor, System.currentTimeMillis());
    }

    /** 取消忽略资产。 */
    public void restore(long id) {
        jdbc.update("DELETE FROM asset_ignored WHERE asset_id=?", id);
    }

    /** 返回资产类型清单（内置优先，再按 key 排序）。 */
    public List<Map<String, Object>> types() {
        return jdbc.query("SELECT `key` AS key, title, builtin FROM asset_types ORDER BY builtin DESC, `key`",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("key", rs.getString("key"));
                    m.put("title", rs.getString("title"));
                    m.put("builtin", rs.getInt("builtin") != 0);
                    return m;
                });
    }

    /** 按主机名查找主机资产（忽略大小写），忽略已隐藏资产。 */
    public Asset findHostByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        List<Long> ids = jdbc.queryForList("""
                SELECT a.id FROM assets a
                LEFT JOIN asset_ignored i ON i.asset_id=a.id
                WHERE a.type_key=? AND LOWER(a.name)=LOWER(?) AND i.asset_id IS NULL
                ORDER BY a.id LIMIT 1
                """, Long.class, TYPE_HOST, name.trim());
        return ids.isEmpty() ? null : get(ids.get(0));
    }

    /** 按实例地址查找中间件实例：自然键为 <类型>:<地址>，地址可精确也可作为后缀。 */
    public List<Asset> instancesByAddr(String addr) {
        if (addr == null || addr.isBlank()) {
            return List.of();
        }
        String value = addr.trim();
        String escaped = value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        List<Long> ids = jdbc.queryForList("""
                SELECT a.id FROM assets a
                LEFT JOIN asset_ignored i ON i.asset_id=a.id
                WHERE a.type_key=? AND (a.natural_key=? OR a.natural_key LIKE ? ESCAPE '!')
                  AND i.asset_id IS NULL
                ORDER BY a.natural_key
                """, Long.class, TYPE_MIDDLEWARE, value, "%:" + escaped);
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** 资产近期变更，按时间倒序。 */
    public List<Map<String, Object>> history(long assetId, int limit) {
        int n = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
        return jdbc.query("""
                SELECT field, old_value, new_value, source, actor, kind, at
                FROM asset_changes WHERE asset_id=? ORDER BY at DESC, id DESC LIMIT ?
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("field", rs.getString("field"));
            m.put("old", rs.getString("old_value"));
            m.put("new", rs.getString("new_value"));
            m.put("source", rs.getString("source"));
            m.put("actor", rs.getString("actor"));
            m.put("kind", rs.getString("kind"));
            m.put("at", rs.getLong("at"));
            return m;
        }, assetId, n);
    }

    /**
     * 以某资产为中心取 N 跳关系邻域；返回节点 id/深度与边端点 id，
     * 由调用方按资源范围进一步过滤并转为对外视图。
     */
    public Map<String, Object> topology(long rootId, int depth, int maxNodes) {
        Asset root = get(rootId);
        if (root == null) {
            return Map.of();
        }
        int hops = Math.max(1, Math.min(depth <= 0 ? 2 : depth, 3));
        int cap = Math.max(1, Math.min(maxNodes <= 0 ? 200 : maxNodes, 500));
        Map<Long, Integer> distance = new LinkedHashMap<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> seenEdges = new HashSet<>();
        Queue<Long> queue = new ArrayDeque<>();
        distance.put(rootId, 0);
        queue.add(rootId);
        boolean[] truncated = {false};
        while (!queue.isEmpty()) {
            long current = queue.poll();
            int nextDepth = distance.get(current) + 1;
            if (nextDepth > hops) {
                continue;
            }
            jdbc.query("SELECT from_id, to_id, kind, source FROM asset_links WHERE from_id=? OR to_id=?",
                    rs -> {
                        long from = rs.getLong(1);
                        long to = rs.getLong(2);
                        String kind = rs.getString(3);
                        String key = from + "|" + to + "|" + kind;
                        if (seenEdges.add(key)) {
                            Map<String, Object> edge = new LinkedHashMap<>();
                            edge.put("fromId", from);
                            edge.put("toId", to);
                            edge.put("kind", kind);
                            edge.put("source", rs.getString(4));
                            edges.add(edge);
                        }
                        long next = from == current ? to : from;
                        if (distance.containsKey(next)) {
                            return;
                        }
                        if (distance.size() + queue.size() >= cap) {
                            truncated[0] = true;
                            return;
                        }
                        distance.put(next, nextDepth);
                        queue.add(next);
                    }, current, current);
        }
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : distance.entrySet()) {
            Asset a = get(e.getKey());
            if (a == null) {
                continue;
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", a.id);
            node.put("typeKey", a.typeKey);
            node.put("naturalKey", a.naturalKey);
            node.put("name", a.name);
            node.put("node", a.node);
            node.put("ignored", a.ignored);
            node.put("root", a.id == rootId);
            node.put("depth", e.getValue());
            nodes.add(node);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rootId", rootId);
        out.put("depth", hops);
        out.put("truncated", truncated[0]);
        out.put("nodes", nodes);
        out.put("edges", edges);
        return out;
    }

    // ---- 报告聚合查询（与英招 Go 版 asset store 对齐） ----

    /** 标签选择器（匹配属性 label.<key>=<value>）。 */
    public record LabelSelector(String key, String value) {
    }

    /** 报告取数条件；nodes/labels 三态：null=不限制，空列表=受限且恒空。 */
    public record ReportFilter(String typeKey, List<String> nodes, List<LabelSelector> labels, long staleBefore) {
        /** 创建 ReportFilter 实例，接收String、List<String>、List<LabelSelector>。 */
        public ReportFilter(String typeKey, List<String> nodes, List<LabelSelector> labels) {
            this(typeKey, nodes, labels, 0);
        }
    }

    /** 台账健康度统计：总数/失联/无责任人/人工与采集冲突/已忽略/窗口内变更。 */
    public record ReportStats(int total, int missing, int noOwner, int conflict, int ignored, int changes) {
    }

    /** 按端点类型、关系类型与来源聚合的关系计数。 */
    public record LinkGroup(String fromType, String kind, String toType, String source, int count) {
    }

    /** 关系总览：关系总数、无关系资产数及分组明细。 */
    public record LinkOverview(int totalLinks, int assetsWithoutLinks, List<LinkGroup> groups) {
    }

    /** SQL WHERE 片段与其参数。 */
    private record Where(String sql, List<Object> args) {
    }

    /**
     * 构造报告查询的 WHERE 条件：类型、排除类型、标签（OR 语义）、忽略状态与节点范围；
     * nodes/labels 为空列表时返回恒假条件。
     */
    private static Where reportWhere(String alias, String typeKey, List<String> nodes,
                                     List<LabelSelector> labels, List<String> excludeTypes,
                                     boolean onlyIgnored) {
        StringBuilder q = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (typeKey != null && !typeKey.isBlank()) {
            q.append(" AND ").append(alias).append(".type_key=?");
            args.add(typeKey.trim());
        }
        if (excludeTypes != null && !excludeTypes.isEmpty()) {
            q.append(" AND ").append(alias).append(".type_key NOT IN (");
            for (int i = 0; i < excludeTypes.size(); i++) {
                q.append(i == 0 ? "?" : ",?");
                args.add(excludeTypes.get(i));
            }
            q.append(")");
        }
        if (labels != null) {
            if (labels.isEmpty()) {
                return new Where(" WHERE 1=0", List.of());
            }
            StringBuilder parts = new StringBuilder();
            for (int i = 0; i < labels.size(); i++) {
                LabelSelector sel = labels.get(i);
                if (i > 0) parts.append(" OR ");
                parts.append("(l.`key`=? AND l.`value`=?)");
                args.add("label." + (sel.key() == null ? "" : sel.key()));
                args.add(sel.value() == null ? "" : sel.value());
            }
            q.append(" AND EXISTS (SELECT 1 FROM asset_attrs l WHERE l.asset_id=")
                    .append(alias).append(".id AND (").append(parts).append("))");
        }
        if (onlyIgnored) {
            q.append(" AND EXISTS (SELECT 1 FROM asset_ignored ig WHERE ig.asset_id=")
                    .append(alias).append(".id)");
        } else {
            q.append(" AND NOT EXISTS (SELECT 1 FROM asset_ignored ig WHERE ig.asset_id=")
                    .append(alias).append(".id)");
        }
        if (nodes != null) {
            if (nodes.isEmpty()) {
                return new Where(" WHERE 1=0", List.of());
            }
            q.append(" AND ").append(alias).append(".node IN (");
            for (int i = 0; i < nodes.size(); i++) {
                q.append(i == 0 ? "?" : ",?");
                args.add(nodes.get(i));
            }
            q.append(")");
        }
        return new Where(q.toString(), args);
    }

    /** 生成可拼接到已有 WHERE 1=1 之后的范围条件片段。 */
    private static String scopeCond(String alias, List<String> nodes, List<LabelSelector> labels) {
        Where w = reportWhere(alias, null, nodes, labels, null, false);
        String prefix = " WHERE 1=1";
        if (w.sql().equals(prefix)) {
            return "";
        }
        if (w.sql().equals(" WHERE 1=0")) {
            return " AND 1=0";
        }
        return w.sql().substring(prefix.length());
    }

    /** 与 {@link #scopeCond} 对应的参数列表。 */
    private static List<Object> scopeArgs(List<String> nodes, List<LabelSelector> labels) {
        Where w = reportWhere("x", null, nodes, labels, null, false);
        return w.args();
    }

    /** 无人工责任人的条件片段。 */
    private static final String OWNER_MISSING =
            " AND NOT EXISTS (SELECT 1 FROM asset_attrs o WHERE o.asset_id=a.id AND o.source='manual'"
                    + " AND o.`key`='owner' AND TRIM(o.`value`) <> '')";
    /** 同一属性同时存在人工与采集来源（值冲突）的条件片段。 */
    private static final String CONFLICT_COND =
            " AND EXISTS (SELECT 1 FROM asset_attrs m WHERE m.asset_id=a.id AND m.source='manual'"
                    + " AND EXISTS (SELECT 1 FROM asset_attrs d WHERE d.asset_id=m.asset_id"
                    + " AND d.`key`=m.`key` AND d.source='discovery'))";
    /** 最近发现时间子查询。 */
    private static final String LAST_SEEN =
            "(SELECT se.last_seen_at FROM asset_seen se WHERE se.asset_id=a.id)";

    /** 执行 COUNT 查询并返回整数结果（null 视为 0）。 */
    private static int countBy(JdbcTemplate jdbc, String sql, List<Object> args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 台账健康度摘要：总数 / 失联 / 无责任人 / 冲突 / 已忽略 / 窗口内变更。 */
    public ReportStats reportStats(ReportFilter f, long changesSince) {
        Where base = reportWhere("a", f.typeKey(), f.nodes(), f.labels(), null, false);
        List<Object> args = new ArrayList<>(base.args());
        int total = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql(), args);

        List<Object> missArgs = new ArrayList<>(base.args());
        missArgs.add(f.staleBefore());
        int missing = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql()
                + " AND " + LAST_SEEN + " < ?", missArgs);

        int noOwner = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql() + OWNER_MISSING,
                new ArrayList<>(base.args()));
        int conflict = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql() + CONFLICT_COND,
                new ArrayList<>(base.args()));

        Where ignoredWhere = reportWhere("a", f.typeKey(), f.nodes(), f.labels(), null, true);
        int ignored = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + ignoredWhere.sql(),
                new ArrayList<>(ignoredWhere.args()));

        int changes = 0;
        if (changesSince > 0) {
            List<Object> changeArgs = new ArrayList<>(base.args());
            changeArgs.add(changesSince);
            changes = countBy(jdbc, "SELECT COUNT(*) FROM asset_changes c JOIN assets a ON a.id=c.asset_id"
                    + base.sql() + " AND c.at >= ?", changeArgs);
        }
        return new ReportStats(total, missing, noOwner, conflict, ignored, changes);
    }

    /** 按筛选条件统计资产数量（默认不含已忽略，与列表口径一致）。 */
    public int countAssets(ReportFilter f) {
        Where w = reportWhere("a", f.typeKey(), f.nodes(), f.labels(), null, false);
        return countBy(jdbc, "SELECT COUNT(*) FROM assets a" + w.sql(), new ArrayList<>(w.args()));
    }

    /** 关系总览：边的两端都必须在范围内，并统计无任何范围内关系的资产数。 */
    public LinkOverview linkOverview(ReportFilter scope) {
        List<String> nodes = scope == null ? null : scope.nodes();
        List<LabelSelector> labels = scope == null ? null : scope.labels();
        String fromCond = scopeCond("f", nodes, labels);
        String toCond = scopeCond("t", nodes, labels);
        List<Object> fromArgs = scopeArgs(nodes, labels);
        List<Object> toArgs = scopeArgs(nodes, labels);

        List<Object> groupArgs = new ArrayList<>(fromArgs);
        groupArgs.addAll(toArgs);
        List<LinkGroup> groups = jdbc.query(
                "SELECT f.type_key, l.kind, t.type_key, l.source, COUNT(*) AS n"
                        + " FROM asset_links l"
                        + " JOIN assets f ON f.id=l.from_id"
                        + " JOIN assets t ON t.id=l.to_id"
                        + " WHERE 1=1" + fromCond + toCond
                        + " GROUP BY f.type_key, l.kind, t.type_key, l.source"
                        + " ORDER BY COUNT(*) DESC, f.type_key, l.kind, t.type_key, l.source",
                (rs, i) -> new LinkGroup(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4) == null ? "" : rs.getString(4), rs.getInt(5)),
                groupArgs.toArray());
        int totalLinks = 0;
        for (LinkGroup g : groups) {
            totalLinks += g.count();
        }

        Where outer = reportWhere("a", null, nodes, labels, List.of("pod", "workload"), false);
        List<Object> noLinkArgs = new ArrayList<>(outer.args());
        noLinkArgs.addAll(toArgs);
        noLinkArgs.addAll(fromArgs);
        int withoutLinks = countBy(jdbc,
                "SELECT COUNT(*) FROM assets a" + outer.sql()
                        + " AND NOT EXISTS (SELECT 1 FROM asset_links l JOIN assets t ON t.id=l.to_id"
                        + " WHERE l.from_id=a.id" + toCond + ")"
                        + " AND NOT EXISTS (SELECT 1 FROM asset_links l JOIN assets f ON f.id=l.from_id"
                        + " WHERE l.to_id=a.id" + fromCond + ")",
                noLinkArgs);
        return new LinkOverview(totalLinks, withoutLinks, groups);
    }
}
