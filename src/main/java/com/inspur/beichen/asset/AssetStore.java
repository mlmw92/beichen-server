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
    /** 内置类型：容器（Pod）。 */
    public static final String TYPE_POD = "pod";
    /** 内置类型：工作负载。 */
    public static final String TYPE_WORKLOAD = "workload";
    /** 内置类型：K8s 服务。 */
    public static final String TYPE_SERVICE = "service";
    /** 内置类型：中间件集群。 */
    public static final String TYPE_MIDDLEWARE_CLUSTER = "middleware-cluster";

    /** 列表默认页大小。 */
    public static final int DEFAULT_LIST_LIMIT = 50;
    /** 列表最大页大小。 */
    public static final int MAX_LIST_LIMIT = 500;
    /** 已忽略过滤：连同已忽略一起返回。 */
    public static final String IGNORED_WITH = "with";
    /** 已忽略过滤：只返回已忽略。 */
    public static final String IGNORED_ONLY = "only";

    /** 类型模型属性统计上限。 */
    private static final int MAX_MODEL_ATTRS = 200;
    /** 默认运行态类型（短命对象，默认不进列表与健康度）。 */
    private static final List<String> EPHEMERAL_TYPES = List.of(TYPE_POD, TYPE_WORKLOAD);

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
                """,
                """
                CREATE TABLE IF NOT EXISTS asset_labels(
                    asset_id BIGINT NOT NULL,
                    `key` VARCHAR(128) NOT NULL,
                    `value` TEXT NOT NULL,
                    updated_at BIGINT NOT NULL,
                    updated_by VARCHAR(128) NOT NULL DEFAULT '',
                    PRIMARY KEY(asset_id, `key`)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS asset_link_suppressions(
                    from_id BIGINT NOT NULL,
                    to_id BIGINT NOT NULL,
                    kind VARCHAR(64) NOT NULL,
                    created_at BIGINT NOT NULL,
                    created_by VARCHAR(128) NOT NULL DEFAULT '',
                    PRIMARY KEY(from_id, to_id, kind)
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
                    {TYPE_HOST, "主机"}, {TYPE_MIDDLEWARE, "中间件实例"},
                    {TYPE_POD, "容器（Pod）"}, {TYPE_WORKLOAD, "工作负载"},
                    {TYPE_SERVICE, "K8s 服务"}, {TYPE_MIDDLEWARE_CLUSTER, "中间件集群"}}) {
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
                boolean changed = old == null || !sameValue(old, value);
                boolean written = true;
                if (changed) {
                    written = upsertAttr(id, e.getKey(), value, "discovery", now, "");
                    if (written && !created) {
                        appendChange(id, e.getKey(), old == null ? "" : old, value,
                                "discovery", "", "update", now, "");
                    }
                }
                // 旧版 Agent 标签以 label.<key> 属性上报：同步写入管理标签表，
                // 但不覆盖人工维护过的标签（updated_by 非空）。
                if (written && e.getKey().startsWith("label.") && e.getKey().length() > 6) {
                    String lk = e.getKey().substring(6);
                    if (!manualLabelExists(id, lk)) {
                        setLabelRow(id, lk, value, now, "");
                    }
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
        appendChange(assetId, field, oldValue, newValue, source, actor, kind, at, "");
    }

    /** 写入一条资产变更记录（带操作关联 id，用于「这次操作改了什么」）。 */
    private void appendChange(long assetId, String field, String oldValue, String newValue,
                              String source, String actor, String kind, long at, String requestId) {
        jdbc.update("""
                INSERT INTO asset_changes(asset_id, field, old_value, new_value, source, actor, kind, at, request_id)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, assetId, field, oldValue == null ? "" : oldValue,
                newValue == null ? "" : newValue, source, actor, kind, at,
                requestId == null ? "" : requestId);
    }

    /** 值比较口径与巡检一致：忽略首尾空白与大小写。 */
    private static boolean sameValue(String a, String b) {
        return (a == null ? "" : a.trim()).equalsIgnoreCase(b == null ? "" : b.trim());
    }

    /** 建立采集发现的关系；重复建立幂等，人工关系不被降级，被人工抑制的边不重建。 */
    public void linkDiscovered(long fromId, long toId, String kind) {
        if (!validLinkKind(kind)) {
            throw new IllegalArgumentException("未知的资产关联类型: " + kind);
        }
        if (fromId == toId) {
            throw new IllegalArgumentException("不能把资产关联到自身");
        }
        if (linkSuppressed(fromId, toId, kind)) {
            return;
        }
        jdbc.update("""
                INSERT INTO asset_links(from_id, to_id, kind, source, created_at)
                VALUES(?,?,?,'discovery',?)
                ON DUPLICATE KEY UPDATE source=source
                """, fromId, toId, kind, System.currentTimeMillis());
    }

    // ---- 资产关联与拓扑（批次 2：关系维护、总览、邻域与筛选子图、按请求查变更） ----

    /** 关系种类白名单：运行于 / 归属 / 依赖 / 暴露。 */
    private static final List<String> LINK_KINDS = List.of("runs_on", "member_of", "depends_on", "exposes");

    /** 单资产邻域默认跳数。 */
    public static final int DEFAULT_TOPOLOGY_DEPTH = 2;
    /** 单资产邻域最大跳数。 */
    public static final int MAX_TOPOLOGY_DEPTH = 3;
    /** 单资产邻域默认节点上限。 */
    public static final int DEFAULT_TOPOLOGY_NODES = 200;
    /** 单资产邻域最大节点上限。 */
    public static final int MAX_TOPOLOGY_NODES = 500;
    /** 筛选子图最大边数上限。 */
    public static final int MAX_TOPOLOGY_EDGES = 1000;
    /** 按请求查变更单次最多返回条数。 */
    public static final int MAX_CHANGES_BY_REQUEST = 500;

    /** 判断关系种类是否在白名单内。 */
    public static boolean validLinkKind(String kind) {
        return kind != null && LINK_KINDS.contains(kind.trim());
    }

    /** 一条有向资产关联（两端用类型 + 自然键表达）。 */
    public record Link(long id, String fromType, String fromKey, String toType, String toKey,
                       String kind, String source, long createdAt) {
    }

    /** 一条被人工抑制（逻辑删除）的资产关联。 */
    public record SuppressedLink(String fromType, String fromKey, String toType, String toKey,
                                 String kind, long createdAt, String createdBy) {
    }

    /** 拓扑节点：资产 + 到中心跳数 + 是否中心。 */
    public record TopologyNode(Asset asset, int depth, boolean root) {
    }

    /** 拓扑边：两端 id 与关系属性。 */
    public record TopologyEdge(long fromId, long toId, String kind, String source) {
    }

    /** 单资产邻域查询结果。 */
    public record TopologyResult(long rootId, int depth, boolean truncated,
                                 List<TopologyNode> nodes, List<TopologyEdge> edges) {
    }

    /** 筛选子图查询条件；scopeNodes/labelSelectors 为资源范围三态。 */
    public static class TopologyFilter {
        /** 关系种类白名单过滤（空=不筛）。 */
        public List<String> kinds;
        /** 边来源过滤（discovery / manual）。 */
        public List<String> sources;
        /** 资产类型过滤（两端任一命中）。 */
        public List<String> types;
        /** 归属节点过滤（两端任一命中）。 */
        public List<String> nodes;
        /** 授权节点范围（null 不限制，空列表恒假）。 */
        public List<String> scopeNodes;
        /** 授权业务标签范围（null 不限制，空列表恒假）。 */
        public List<LabelSelector> labelSelectors;
        /** 边数上限（默认/最大 1000）。 */
        public int maxEdges;
        /** 节点数上限（默认/最大 500）。 */
        public int maxNodes;
    }

    /** 筛选子图查询结果。 */
    public record TopologyGraph(List<TopologyNode> nodes, List<TopologyEdge> edges,
                                int total, boolean truncated) {
    }

    /** 按请求关联 ID 查到的一条变更（带资产身份）。 */
    public record RequestChange(long id, long assetId, String typeKey, String naturalKey,
                                String name, String node, String field, String oldValue, String newValue,
                                String source, String actor, String kind, long at, String requestId) {
    }

    /** 按请求关联 ID 查变更的结果与截断标记。 */
    public record ChangesByRequestResult(List<RequestChange> changes, boolean truncated) {
    }

    /** 校验关系类型并确认两端资产存在且不是自关联。 */
    private void requireLinkPair(long fromId, long toId, String kind) {
        if (!validLinkKind(kind)) {
            throw new IllegalArgumentException("未知的资产关联类型: " + kind);
        }
        if (fromId == toId) {
            throw new IllegalArgumentException("不能把资产关联到自身");
        }
        if (get(fromId) == null || get(toId) == null) {
            throw new IllegalArgumentException("关联两端资产不存在");
        }
    }

    /** 查询某条边是否被人工抑制。 */
    private boolean linkSuppressed(long fromId, long toId, String kind) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM asset_link_suppressions WHERE from_id=? AND to_id=? AND kind=?",
                Integer.class, fromId, toId, kind);
        return n != null && n > 0;
    }

    /** 查询与某资产直接相关的关联（出边与入边），按种类与自然键排序。 */
    public List<Link> linksOf(long assetId) {
        return jdbc.query("""
                SELECT l.id, l.kind, l.source, l.created_at,
                       f.type_key, f.natural_key, t.type_key, t.natural_key
                FROM asset_links l
                JOIN assets f ON f.id=l.from_id
                JOIN assets t ON t.id=l.to_id
                WHERE l.from_id=? OR l.to_id=?
                ORDER BY l.kind, f.natural_key, t.natural_key
                """, (rs, i) -> new Link(
                rs.getLong(1), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(2), normalizeLinkSource(rs.getString(3)), rs.getLong(4)),
                assetId, assetId);
    }

    /** 查询与某资产相关的全部抑制记录（出边与入边），按种类与自然键排序。 */
    public List<SuppressedLink> suppressedLinksOf(long assetId) {
        return jdbc.query("""
                SELECT sp.kind, sp.created_at, sp.created_by,
                       f.type_key, f.natural_key, t.type_key, t.natural_key
                FROM asset_link_suppressions sp
                JOIN assets f ON f.id=sp.from_id
                JOIN assets t ON t.id=sp.to_id
                WHERE sp.from_id=? OR sp.to_id=?
                ORDER BY sp.kind, f.natural_key, t.natural_key
                """, (rs, i) -> new SuppressedLink(
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getString(1), rs.getLong(2), rs.getString(3) == null ? "" : rs.getString(3)),
                assetId, assetId);
    }

    /** 来源空值归一为 discovery。 */
    private static String normalizeLinkSource(String source) {
        return source == null || source.isEmpty() ? "discovery" : source;
    }

    /** 人工建立（或认领）一条关联：取消抑制并升级为 manual。 */
    public void linkManual(long fromId, long toId, String kind) {
        requireLinkPair(fromId, toId, kind);
        jdbc.update("DELETE FROM asset_link_suppressions WHERE from_id=? AND to_id=? AND kind=?",
                fromId, toId, kind);
        jdbc.update("""
                INSERT INTO asset_links(from_id, to_id, kind, source, created_at)
                VALUES(?,?,?,'manual',?)
                ON DUPLICATE KEY UPDATE source='manual'
                """, fromId, toId, kind, System.currentTimeMillis());
    }

    /** 人工解除关联（逻辑删除）：删边并落抑制记录，采集不得重建。 */
    public void unlinkManual(long fromId, long toId, String kind, String actor) {
        requireLinkPair(fromId, toId, kind);
        jdbc.update("DELETE FROM asset_links WHERE from_id=? AND to_id=? AND kind=?",
                fromId, toId, kind);
        long now = System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO asset_link_suppressions(from_id, to_id, kind, created_at, created_by)
                VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE created_at=VALUES(created_at), created_by=VALUES(created_by)
                """, fromId, toId, kind, now, actor == null ? "" : actor);
    }

    /** 取消人工抑制，允许采集侧重新建立这条边（幂等）。 */
    public void restoreDiscovered(long fromId, long toId, String kind) {
        requireLinkPair(fromId, toId, kind);
        jdbc.update("DELETE FROM asset_link_suppressions WHERE from_id=? AND to_id=? AND kind=?",
                fromId, toId, kind);
    }

    /** 写入属性；采集来源遇到同 key 人工值时拒绝覆盖并返回 false。 */
    private boolean upsertAttr(long assetId, String key, String value, String source, long now) {
        return upsertAttr(assetId, key, value, source, now, "");
    }

    /** 写入属性并记录更新人；采集来源遇到同 key 人工值时拒绝覆盖并返回 false。 */
    private boolean upsertAttr(long assetId, String key, String value, String source, long now, String actor) {
        if (!"manual".equals(source)) {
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
        }
        jdbc.update("""
                INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by)
                VALUES(?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE `value`=VALUES(`value`), updated_at=VALUES(updated_at),
                  updated_by=VALUES(updated_by)
                """, assetId, key, value == null ? "" : value, source, now, actor == null ? "" : actor);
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

    /** 按 ID 读取资产（含属性、标签、忽略状态与最近发现时间），不存在返回 null。 */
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
            List<Asset.AttrDetail> details = new ArrayList<>();
            Map<String, String> discovery = new LinkedHashMap<>();
            Map<String, String> manual = new LinkedHashMap<>();
            jdbc.query("""
                    SELECT `key`, `value`, source, updated_at, updated_by
                    FROM asset_attrs WHERE asset_id=? ORDER BY `key`, source
                    """, rs -> {
                Asset.AttrDetail d = new Asset.AttrDetail();
                d.key = rs.getString("key");
                d.value = rs.getString("value");
                d.source = rs.getString("source");
                d.updatedAt = rs.getLong("updated_at");
                d.updatedBy = rs.getString("updated_by");
                details.add(d);
                if ("manual".equals(d.source)) {
                    manual.put(d.key, d.value);
                } else if ("discovery".equals(d.source)) {
                    discovery.put(d.key, d.value);
                }
            }, id);
            a.attrDetails = details;
            Map<String, String> effective = new LinkedHashMap<>(discovery);
            effective.putAll(manual);
            a.attrs = effective;
            a.labels = labelsOf(id, effective);
            jdbc.query("SELECT reason, ignored_by, ignored_at FROM asset_ignored WHERE asset_id=?", rs -> {
                a.ignored = true;
                a.ignoreReason = rs.getString(1);
                a.ignoredBy = rs.getString(2);
                a.ignoredAt = rs.getLong(3);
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

    /** 读取资产标签：以 asset_labels 为准，旧版 label.<key> 属性仅在未维护同名标签时兜底。 */
    private Map<String, String> labelsOf(long id, Map<String, String> effectiveAttrs) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT `key`, `value` FROM asset_labels WHERE asset_id=? ORDER BY `key`", rs -> {
            out.put(rs.getString(1), rs.getString(2));
        }, id);
        for (Map.Entry<String, String> e : effectiveAttrs.entrySet()) {
            if (e.getKey().startsWith("label.") && e.getKey().length() > 6) {
                out.putIfAbsent(e.getKey().substring(6), e.getValue());
            }
        }
        return out;
    }

    /** 读取资产全部属性生效值（人工优先，按 key 排序）。 */
    public Map<String, String> attrs(long id) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT `key`, `value` FROM asset_attrs WHERE asset_id=? ORDER BY `key`, source",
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

    /** 忽略资产（重复忽略则更新原因与操作者），返回最新资产。 */
    public Asset ignore(long id, String reason, String actor) {
        jdbc.update("""
                INSERT INTO asset_ignored(asset_id, reason, ignored_by, ignored_at) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE reason=VALUES(reason), ignored_by=VALUES(ignored_by), ignored_at=VALUES(ignored_at)
                """, id, reason == null ? "" : reason, actor == null ? "" : actor, System.currentTimeMillis());
        return get(id);
    }

    /** 取消忽略资产，返回最新资产。 */
    public Asset restore(long id) {
        jdbc.update("DELETE FROM asset_ignored WHERE asset_id=?", id);
        return get(id);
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

    /**
     * 按日志来源与归属节点反查资产（供日志 → 资产联动）。
     *
     * <p>只认人工声明的 {@code logSource} 属性：采集侧不会上报它，出现采集值只可能是脏数据；
     * 节点参与匹配，避免同一来源名在多台机器上被混成一条。node 为空时只按来源名返回全部候选。</p>
     *
     * @param source 日志来源 id（Agent 的 logSources[].id）
     * @param node   归属节点，空串表示不限定节点
     * @return 匹配的资产列表（按 ID 升序）
     */
    public List<Asset> assetsByLogSource(String source, String node) {
        String src = source == null ? "" : source.trim();
        if (src.isEmpty()) {
            return List.of();
        }
        String nd = node == null ? "" : node.trim();
        List<Long> ids;
        if (nd.isEmpty()) {
            ids = jdbc.queryForList("""
                    SELECT DISTINCT a.id FROM assets a
                    JOIN asset_attrs t ON t.asset_id=a.id
                    WHERE t.`key`='logSource' AND t.source='manual' AND t.`value`=?
                    ORDER BY a.id
                    """, Long.class, src);
        } else {
            ids = jdbc.queryForList("""
                    SELECT DISTINCT a.id FROM assets a
                    JOIN asset_attrs t ON t.asset_id=a.id
                    WHERE t.`key`='logSource' AND t.source='manual' AND t.`value`=? AND a.node=?
                    ORDER BY a.id
                    """, Long.class, src, nd);
        }
        return loadAssets(ids);
    }

    /**
     * 按节点 + 命名空间 + Pod 名反查容器资产（供容器日志 → 资产联动）。
     *
     * <p>只用（节点、命名空间、名字）而不是自然键：Pod 自然键含集群，而容器日志路径里没有集群标识。
     * 类型必须为 {@code pod}，节点为空表示不限定节点；命名空间或名字为空直接返回空。</p>
     *
     * @param node      归属节点，空串表示不限定节点
     * @param namespace Pod 命名空间
     * @param name      Pod 名
     * @return 匹配的容器资产列表（按 ID 升序）
     */
    public List<Asset> assetsByPod(String node, String namespace, String name) {
        String ns = namespace == null ? "" : namespace.trim();
        String pod = name == null ? "" : name.trim();
        if (ns.isEmpty() || pod.isEmpty()) {
            return List.of();
        }
        String nd = node == null ? "" : node.trim();
        List<Long> ids;
        if (nd.isEmpty()) {
            ids = jdbc.queryForList("""
                    SELECT DISTINCT a.id FROM assets a
                    JOIN asset_attrs t ON t.asset_id=a.id
                    WHERE a.type_key=? AND t.`key`='namespace' AND t.`value`=? AND a.name=?
                    ORDER BY a.id
                    """, Long.class, TYPE_POD, ns, pod);
        } else {
            ids = jdbc.queryForList("""
                    SELECT DISTINCT a.id FROM assets a
                    JOIN asset_attrs t ON t.asset_id=a.id
                    WHERE a.type_key=? AND t.`key`='namespace' AND t.`value`=? AND a.name=? AND a.node=?
                    ORDER BY a.id
                    """, Long.class, TYPE_POD, ns, pod, nd);
        }
        return loadAssets(ids);
    }

    /** 按 ID 列表顺序加载完整资产，跳过已不存在的记录。 */
    private List<Asset> loadAssets(List<Long> ids) {
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** 资产近期变更，按时间倒序（含记录 ID 与操作关联 ID）。 */
    public List<Map<String, Object>> history(long assetId, int limit) {
        int n = limit <= 0 ? 200 : Math.min(limit, 1000);
        return jdbc.query("""
                SELECT id, request_id, field, old_value, new_value, source, actor, kind, at
                FROM asset_changes WHERE asset_id=? ORDER BY at DESC, id DESC LIMIT ?
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("requestId", rs.getString("request_id"));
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

    // ---- 资产台账增强：筛选、标签、人工维护、生命周期与类型模型 ----

    /** 资产列表筛选条件；nodes/labelSelectors 为授权范围三态（null 不限制，空列表恒假）。 */
    public static class AssetFilter {
        /** 类型 key。 */
        public String typeKey = "";
        /** 排除的类型列表（默认排除短命对象）。 */
        public List<String> excludeTypes;
        /** 单节点精确筛选。 */
        public String node = "";
        /** 关键词（匹配名称、自然键与属性值）。 */
        public String keyword = "";
        /** 授权节点范围。 */
        public List<String> nodes;
        /** 来源筛选（auto / manual / mixed）。 */
        public String source = "";
        /** 状态筛选（online / missing / archived）。 */
        public String status = "";
        /** 失联判定分界时刻（毫秒）。 */
        public long staleBefore;
        /** 只返回无责任人资产。 */
        public boolean ownerMissing;
        /** 只返回存在人工与采集冲突的资产。 */
        public boolean conflict;
        /** 已忽略资产可见性（空/with/only）。 */
        public String ignored = "";
        /** 标签筛选（key 或 key:value）。 */
        public String label = "";
        /** 授权业务标签范围。 */
        public List<LabelSelector> labelSelectors;
        /** 页大小。 */
        public int limit;
        /** 偏移量。 */
        public int offset;

        /** 复制筛选条件，便于统计时局部改写。 */
        AssetFilter copy() {
            AssetFilter c = new AssetFilter();
            c.typeKey = typeKey;
            c.excludeTypes = excludeTypes;
            c.node = node;
            c.keyword = keyword;
            c.nodes = nodes;
            c.source = source;
            c.status = status;
            c.staleBefore = staleBefore;
            c.ownerMissing = ownerMissing;
            c.conflict = conflict;
            c.ignored = ignored;
            c.label = label;
            c.labelSelectors = labelSelectors;
            c.limit = limit;
            c.offset = offset;
            return c;
        }
    }

    /** 台账健康度统计：总数 / 失联 / 无责任人 / 冲突 / 窗口内变更 / 已忽略。 */
    public record Stats(int total, int missing, int noOwner, int conflict, int changes, int ignored) {
    }

    /** 类型模型写入未知类型时抛出（接口层映射为 404）。 */
    public static class TypeNotFoundException extends RuntimeException {
        /** 创建异常。 */
        public TypeNotFoundException(String message) {
            super(message);
        }
    }

    /** 判断人工是否维护过该标签（人工标签 updated_by 非空，采集同步为空串）。 */
    private boolean manualLabelExists(long assetId, String key) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM asset_labels WHERE asset_id=? AND `key`=? AND updated_by<>''",
                Integer.class, assetId, key);
        return n != null && n > 0;
    }

    /** 写入/覆盖一条标签（不写变更历史，由调用方决定是否记录）。 */
    private void setLabelRow(long assetId, String key, String value, long at, String actor) {
        jdbc.update("""
                INSERT INTO asset_labels(asset_id, `key`, `value`, updated_at, updated_by)
                VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE `value`=VALUES(`value`), updated_at=VALUES(updated_at),
                  updated_by=VALUES(updated_by)
                """, assetId, key, value == null ? "" : value, at, actor == null ? "" : actor);
    }

    /** 构造资产查询 WHERE 条件；列表、计数、摘要、类型模型共用同一套口径。 */
    private static Where assetWhere(String alias, AssetFilter f) {
        AssetFilter x = f == null ? new AssetFilter() : f;
        StringBuilder q = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (x.typeKey != null && !x.typeKey.isBlank()) {
            q.append(" AND ").append(alias).append(".type_key=?");
            args.add(x.typeKey.trim());
        }
        if (x.excludeTypes != null && !x.excludeTypes.isEmpty()) {
            q.append(" AND ").append(alias).append(".type_key NOT IN (");
            for (int i = 0; i < x.excludeTypes.size(); i++) {
                q.append(i == 0 ? "?" : ",?");
                args.add(x.excludeTypes.get(i));
            }
            q.append(")");
        }
        if (x.node != null && !x.node.isBlank()) {
            q.append(" AND ").append(alias).append(".node=?");
            args.add(x.node.trim());
        }
        if (x.keyword != null && !x.keyword.isBlank()) {
            String like = "%" + x.keyword.trim() + "%";
            q.append(" AND (").append(alias).append(".natural_key LIKE ? OR ").append(alias)
                    .append(".name LIKE ? OR EXISTS (SELECT 1 FROM asset_attrs v WHERE v.asset_id=")
                    .append(alias).append(".id AND v.`value` LIKE ?))");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (IGNORED_ONLY.equals(x.ignored)) {
            q.append(" AND EXISTS (SELECT 1 FROM asset_ignored ig WHERE ig.asset_id=").append(alias).append(".id)");
        } else if (!IGNORED_WITH.equals(x.ignored)) {
            q.append(" AND NOT EXISTS (SELECT 1 FROM asset_ignored ig WHERE ig.asset_id=").append(alias).append(".id)");
        }
        if (x.label != null && !x.label.isBlank()) {
            String lb = x.label.trim();
            int sep = lb.indexOf(':');
            String key = sep >= 0 ? lb.substring(0, sep).trim() : lb;
            String value = sep >= 0 ? lb.substring(sep + 1).trim() : "";
            if (!key.isEmpty()) {
                if (!value.isEmpty()) {
                    q.append(" AND (EXISTS (SELECT 1 FROM asset_labels l WHERE l.asset_id=").append(alias)
                            .append(".id AND l.`key`=? AND l.`value`=?) OR (NOT EXISTS (SELECT 1 FROM asset_labels l0 WHERE l0.asset_id=")
                            .append(alias).append(".id AND l0.`key`=?) AND EXISTS (SELECT 1 FROM asset_attrs lv WHERE lv.asset_id=")
                            .append(alias).append(".id AND lv.`key`=? AND lv.`value`=?)))");
                    args.add(key);
                    args.add(value);
                    args.add(key);
                    args.add("label." + key);
                    args.add(value);
                } else {
                    q.append(" AND (EXISTS (SELECT 1 FROM asset_labels l WHERE l.asset_id=").append(alias)
                            .append(".id AND l.`key`=?) OR (NOT EXISTS (SELECT 1 FROM asset_labels l0 WHERE l0.asset_id=")
                            .append(alias).append(".id AND l0.`key`=?) AND EXISTS (SELECT 1 FROM asset_attrs lv WHERE lv.asset_id=")
                            .append(alias).append(".id AND lv.`key`=?)))");
                    args.add(key);
                    args.add(key);
                    args.add("label." + key);
                }
            }
        }
        if (x.labelSelectors != null) {
            if (x.labelSelectors.isEmpty()) {
                return new Where(" WHERE 1=0", List.of());
            }
            StringBuilder parts = new StringBuilder();
            for (int i = 0; i < x.labelSelectors.size(); i++) {
                LabelSelector sel = x.labelSelectors.get(i);
                String key = sel.key() == null ? "" : sel.key().trim();
                String value = sel.value() == null ? "" : sel.value();
                if (i > 0) {
                    parts.append(" OR ");
                }
                parts.append("(EXISTS (SELECT 1 FROM asset_labels l WHERE l.asset_id=").append(alias)
                        .append(".id AND l.`key`=? AND l.`value`=?) OR (NOT EXISTS (SELECT 1 FROM asset_labels l0 WHERE l0.asset_id=")
                        .append(alias).append(".id AND l0.`key`=?) AND EXISTS (SELECT 1 FROM asset_attrs lv WHERE lv.asset_id=")
                        .append(alias).append(".id AND lv.`key`=? AND lv.`value`=?)))");
                args.add(key);
                args.add(value);
                args.add(key);
                args.add("label." + key);
                args.add(value);
            }
            q.append(" AND (").append(parts).append(")");
        }
        if ("archived".equals(x.status)) {
            q.append(" AND NOT EXISTS (SELECT 1 FROM asset_attrs d WHERE d.asset_id=").append(alias)
                    .append(".id AND d.source='discovery')");
        } else if ("missing".equals(x.status)) {
            q.append(" AND (SELECT se.last_seen_at FROM asset_seen se WHERE se.asset_id=").append(alias)
                    .append(".id) < ?");
            args.add(x.staleBefore);
        } else if ("online".equals(x.status)) {
            q.append(" AND (SELECT se.last_seen_at FROM asset_seen se WHERE se.asset_id=").append(alias)
                    .append(".id) >= ?");
            args.add(x.staleBefore);
        }
        if ("auto".equals(x.source)) {
            q.append(" AND NOT ").append(hasManualExpr(alias));
        } else if ("mixed".equals(x.source)) {
            q.append(" AND ").append(conflictExpr(alias));
        } else if ("manual".equals(x.source)) {
            q.append(" AND ").append(hasManualExpr(alias)).append(" AND NOT ").append(conflictExpr(alias));
        }
        if (x.ownerMissing) {
            q.append(ownerMissingCond(alias));
        }
        if (x.conflict) {
            q.append(conflictCond(alias));
        }
        if (x.nodes != null) {
            if (x.nodes.isEmpty()) {
                return new Where(" WHERE 1=0", List.of());
            }
            q.append(" AND ").append(alias).append(".node IN (");
            for (int i = 0; i < x.nodes.size(); i++) {
                q.append(i == 0 ? "?" : ",?");
                args.add(x.nodes.get(i));
            }
            q.append(")");
        }
        return new Where(q.toString(), args);
    }

    /** 以资产 alias 为基准的「存在人工值」条件表达式（不带 AND 前缀）。 */
    private static String hasManualExpr(String alias) {
        return "EXISTS (SELECT 1 FROM asset_attrs m WHERE m.asset_id=" + alias + ".id AND m.source='manual')";
    }

    /** 以资产 alias 为基准的「人工与采集同字段并存」条件表达式（不带 AND 前缀）。 */
    private static String conflictExpr(String alias) {
        return "EXISTS (SELECT 1 FROM asset_attrs m WHERE m.asset_id=" + alias + ".id AND m.source='manual'"
                + " AND EXISTS (SELECT 1 FROM asset_attrs d WHERE d.asset_id=m.asset_id"
                + " AND d.`key`=m.`key` AND d.source='discovery'))";
    }

    /** 以资产 alias 为基准的「人工与采集同字段并存」条件片段（带 AND 前缀）。 */
    private static String conflictCond(String alias) {
        return " AND " + conflictExpr(alias);
    }

    /** 以资产 alias 为基准的「人工未指派责任人」条件片段。 */
    private static String ownerMissingCond(String alias) {
        return " AND NOT EXISTS (SELECT 1 FROM asset_attrs o WHERE o.asset_id=" + alias + ".id"
                + " AND o.source='manual' AND o.`key`='owner' AND TRIM(o.`value`) <> '')";
    }

    /** 按筛选条件统计资产数（忽略分页）。 */
    public int countFiltered(AssetFilter f) {
        Where w = assetWhere("a", f);
        return countBy(jdbc, "SELECT COUNT(*) FROM assets a" + w.sql(), new ArrayList<>(w.args()));
    }

    /** 按筛选条件分页查询资产（按类型 + 自然键稳定排序）。 */
    public List<Asset> listFiltered(AssetFilter f) {
        AssetFilter x = f == null ? new AssetFilter() : f;
        Where w = assetWhere("a2", x);
        int limit = x.limit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(x.limit, MAX_LIST_LIMIT);
        int offset = Math.max(x.offset, 0);
        List<Object> args = new ArrayList<>(w.args());
        args.add(limit);
        args.add(offset);
        List<Long> ids = jdbc.queryForList("SELECT a2.id FROM assets a2" + w.sql()
                + " ORDER BY a2.type_key, a2.natural_key LIMIT ? OFFSET ?", Long.class, args.toArray());
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** 按筛选条件取全部资产（不分页，导出使用）。 */
    public List<Asset> listAll(AssetFilter f) {
        Where w = assetWhere("a2", f);
        List<Long> ids = jdbc.queryForList("SELECT a2.id FROM assets a2" + w.sql()
                + " ORDER BY a2.type_key, a2.natural_key", Long.class, w.args().toArray());
        List<Asset> out = new ArrayList<>();
        for (Long id : ids) {
            Asset a = get(id);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** 台账健康度摘要：与列表共用同一套筛选条件。 */
    public Stats stats(AssetFilter f, long changesSince) {
        AssetFilter x = f == null ? new AssetFilter() : f;
        Where base = assetWhere("a", x);
        List<Object> baseArgs = new ArrayList<>(base.args());
        int total = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql(), new ArrayList<>(baseArgs));

        List<Object> missArgs = new ArrayList<>(baseArgs);
        missArgs.add(x.staleBefore);
        int missing = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql()
                + " AND (SELECT se.last_seen_at FROM asset_seen se WHERE se.asset_id=a.id) < ?", missArgs);
        int noOwner = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql()
                + ownerMissingCond("a"), new ArrayList<>(baseArgs));
        int conflict = countBy(jdbc, "SELECT COUNT(*) FROM assets a" + base.sql()
                + conflictCond("a"), new ArrayList<>(baseArgs));

        AssetFilter onlyIgnored = x.copy();
        onlyIgnored.ignored = IGNORED_ONLY;
        onlyIgnored.limit = 0;
        onlyIgnored.offset = 0;
        int ignored = countFiltered(onlyIgnored);

        int changes = 0;
        if (changesSince > 0) {
            List<Object> changeArgs = new ArrayList<>(baseArgs);
            changeArgs.add(changesSince);
            changes = countBy(jdbc, "SELECT COUNT(*) FROM asset_changes c JOIN assets a ON a.id=c.asset_id"
                    + base.sql() + " AND c.at >= ?", changeArgs);
        }
        return new Stats(total, missing, noOwner, conflict, changes, ignored);
    }

    /** 取某标签键的候选取值（去重、有序），按节点与业务标签范围收窄。 */
    public List<String> distinctLabelValues(String key, List<String> nodes, List<LabelSelector> selectors) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) {
            return List.of();
        }
        if (selectors != null && selectors.isEmpty()) {
            return List.of();
        }
        if (nodes != null && nodes.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT x.`value` FROM (
                    SELECT asset_id, `value` FROM asset_labels WHERE `key`=?
                    UNION ALL
                    SELECT asset_id, `value` FROM asset_attrs WHERE `key`=?
                ) x JOIN assets a ON a.id=x.asset_id WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        args.add(k);
        args.add("label." + k);
        if (nodes != null) {
            sql.append(" AND a.node IN (");
            for (int i = 0; i < nodes.size(); i++) {
                sql.append(i == 0 ? "?" : ",?");
                args.add(nodes.get(i));
            }
            sql.append(")");
        }
        if (selectors != null && !selectors.isEmpty()) {
            sql.append(" AND (");
            for (int i = 0; i < selectors.size(); i++) {
                LabelSelector sel = selectors.get(i);
                String sk = sel.key() == null ? "" : sel.key().trim();
                String sv = sel.value() == null ? "" : sel.value();
                if (i > 0) {
                    sql.append(" OR ");
                }
                sql.append("(EXISTS (SELECT 1 FROM asset_labels l WHERE l.asset_id=a.id AND l.`key`=? AND l.`value`=?)")
                        .append(" OR (NOT EXISTS (SELECT 1 FROM asset_labels l0 WHERE l0.asset_id=a.id AND l0.`key`=?)")
                        .append(" AND EXISTS (SELECT 1 FROM asset_attrs lv WHERE lv.asset_id=a.id AND lv.`key`=? AND lv.`value`=?)))");
                args.add(sk);
                args.add(sv);
                args.add(sk);
                args.add("label." + sk);
                args.add(sv);
            }
            sql.append(")");
        }
        sql.append(" ORDER BY x.`value`");
        return jdbc.queryForList(sql.toString(), String.class, args.toArray());
    }

    /** 判断资产类型是否已注册。 */
    public boolean typeExists(String key) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM asset_types WHERE `key`=?",
                Integer.class, key == null ? "" : key.trim());
        return n != null && n > 0;
    }

    /** 读取类型模型 schema（坏数据按空模型降级）。 */
    private AssetTypeSchema schemaOfType(String typeKey) {
        try {
            String raw = jdbc.queryForObject("SELECT `schema` FROM asset_types WHERE `key`=?",
                    String.class, typeKey);
            return AssetTypeSchema.decode(raw);
        } catch (RuntimeException e) {
            return new AssetTypeSchema();
        }
    }

    /** 按类型属性字典校验人工值；未配置字典的字段直接放行。 */
    private void validateManualAttrs(String typeKey, Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        AssetTypeSchema schema = schemaOfType(typeKey);
        if (schema.attrMeta == null || schema.attrMeta.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(attrs.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            AssetTypeSchema.AttrMeta meta = schema.attrMeta.get(key);
            if (meta != null) {
                AssetTypeSchema.validateAttrValue(key, meta, attrs.get(key));
            }
        }
    }

    /** 清洗人工属性：去首尾空白键、丢弃空键，值保持原样。 */
    private static Map<String, String> cleanAttrs(Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            if (!key.isEmpty()) {
                out.put(key, e.getValue() == null ? "" : e.getValue());
            }
        }
        return out;
    }

    /** 清洗恢复字段列表：去空白、去空项、去重并保持顺序。 */
    private static List<String> cleanResetKeys(List<String> keys) {
        List<String> out = new ArrayList<>();
        if (keys == null) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String key : keys) {
            String k = key == null ? "" : key.trim();
            if (!k.isEmpty() && seen.add(k)) {
                out.add(k);
            }
        }
        return out;
    }

    /** 人工新建资产：写入 manual 来源属性与 initial 变更；重复键抛 IllegalStateException。 */
    public Asset createManual(String typeKey, String naturalKey, String name, String node,
                              Map<String, String> attrs, String actor, String requestId) {
        String type = typeKey == null ? "" : typeKey.trim();
        String key = naturalKey == null ? "" : naturalKey.trim();
        if (type.isEmpty() || key.isEmpty()) {
            throw new IllegalArgumentException("资产类型与自然键不能为空");
        }
        if (!typeExists(type)) {
            throw new IllegalArgumentException("资产类型 \"" + type + "\" 未注册");
        }
        if (findId(type, key) != null) {
            throw new IllegalStateException("该资产已存在，请改用更新接口");
        }
        Map<String, String> clean = cleanAttrs(attrs);
        validateManualAttrs(type, clean);
        long now = System.currentTimeMillis();
        String safeName = name == null ? "" : name.trim();
        String safeNode = node == null ? "" : node.trim();
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO assets(type_key, natural_key, name, node, created_at, updated_at)
                    VALUES(?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, type);
            ps.setString(2, key);
            ps.setString(3, safeName);
            ps.setString(4, safeNode);
            ps.setLong(5, now);
            ps.setLong(6, now);
            return ps;
        }, kh);
        Number generated = kh.getKey();
        long id = generated == null ? findId(type, key) : generated.longValue();
        for (Map.Entry<String, String> e : clean.entrySet()) {
            upsertAttr(id, e.getKey(), e.getValue(), "manual", now, actor);
        }
        appendChange(id, "asset", "", key, "manual", actor, "initial", now, requestId);
        return get(id);
    }

    /** 删除指定字段的人工值并逐字段记录变更，返回实际删除条数。 */
    private int deleteManualAttrs(long assetId, List<String> keys, long now, String actor, String requestId) {
        int removed = 0;
        for (String key : keys) {
            String old = manualValue(assetId, key);
            if (old == null) {
                continue;
            }
            jdbc.update("DELETE FROM asset_attrs WHERE asset_id=? AND `key`=? AND source='manual'",
                    assetId, key);
            appendChange(assetId, key, old, "", "manual", actor, "update", now, requestId);
            removed++;
        }
        return removed;
    }

    /** 查询某字段人工值，不存在返回 null。 */
    private String manualValue(long assetId, String key) {
        try {
            return jdbc.queryForObject(
                    "SELECT `value` FROM asset_attrs WHERE asset_id=? AND `key`=? AND source='manual'",
                    String.class, assetId, key);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    /** 人工维护已有资产：先恢复 resetAttrs 指定字段，再写入名称与属性人工值。 */
    public Asset updateManual(long id, String name, Map<String, String> attrs,
                              List<String> resetKeys, String actor, String requestId) {
        Asset current = get(id);
        if (current == null) {
            throw new IllegalArgumentException("资产不存在");
        }
        Map<String, String> clean = cleanAttrs(attrs);
        validateManualAttrs(current.typeKey, clean);
        List<String> reset = cleanResetKeys(resetKeys);
        long now = System.currentTimeMillis();
        boolean changed = false;
        if (!reset.isEmpty()) {
            int removed = deleteManualAttrs(id, reset, now, actor, requestId);
            if (removed == 0) {
                throw new IllegalArgumentException("这些字段没有人工值，无需恢复");
            }
            changed = true;
        }
        String nextName = current.name == null ? "" : current.name;
        String candidate = name == null ? "" : name.trim();
        if (!candidate.isEmpty() && !sameValue(current.name, candidate)) {
            appendChange(id, "name", current.name == null ? "" : current.name, candidate,
                    "manual", actor, "update", now, requestId);
            nextName = candidate;
            changed = true;
        }
        List<String> keys = new ArrayList<>(clean.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            String value = clean.get(key);
            String old = manualValue(id, key);
            if (old != null && sameValue(old, value)) {
                continue;
            }
            upsertAttr(id, key, value, "manual", now, actor);
            appendChange(id, key, old == null ? "" : old, value, "manual", actor, "update", now, requestId);
            changed = true;
        }
        if (changed) {
            jdbc.update("UPDATE assets SET name=?, updated_at=? WHERE id=?", nextName, now, id);
        }
        return get(id);
    }

    /** 维护资产标签：写入/覆盖 labels 并删除 remove 中的键，逐项记录变更历史。 */
    public Asset setLabels(long assetId, Map<String, String> labels, List<String> remove,
                           String actor, String requestId) {
        Asset current = get(assetId);
        if (current == null) {
            throw new IllegalArgumentException("资产不存在");
        }
        Map<String, String> clean = new LinkedHashMap<>();
        if (labels != null) {
            for (Map.Entry<String, String> e : labels.entrySet()) {
                String k = e.getKey() == null ? "" : e.getKey().trim();
                if (k.isEmpty()) {
                    throw new IllegalArgumentException("标签键不能为空");
                }
                clean.put(k, e.getValue() == null ? "" : e.getValue().trim());
            }
        }
        List<String> removeKeys = new ArrayList<>();
        Set<String> removeSeen = new LinkedHashSet<>();
        if (remove != null) {
            for (String raw : remove) {
                String k = raw == null ? "" : raw.trim();
                if (k.isEmpty()) {
                    continue;
                }
                if (clean.containsKey(k)) {
                    throw new IllegalArgumentException("标签 " + k + " 同时出现在写入与删除中");
                }
                if (removeSeen.add(k)) {
                    removeKeys.add(k);
                }
            }
        }
        Collections.sort(removeKeys);
        List<String> setKeys = new ArrayList<>(clean.keySet());
        Collections.sort(setKeys);
        long now = System.currentTimeMillis();
        for (String k : removeKeys) {
            if (!current.labels.containsKey(k)) {
                continue;
            }
            String old = current.labels.get(k);
            jdbc.update("DELETE FROM asset_labels WHERE asset_id=? AND `key`=?", assetId, k);
            jdbc.update("DELETE FROM asset_attrs WHERE asset_id=? AND `key`=?", assetId, "label." + k);
            appendChange(assetId, "label:" + k, old, "", "manual", actor, "update", now, requestId);
        }
        for (String k : setKeys) {
            String value = clean.get(k);
            boolean exists = current.labels.containsKey(k);
            String old = current.labels.get(k);
            if (exists && sameValue(old, value)) {
                continue;
            }
            setLabelRow(assetId, k, value, now, actor);
            jdbc.update("DELETE FROM asset_attrs WHERE asset_id=? AND `key`=?", assetId, "label." + k);
            appendChange(assetId, "label:" + k, exists && old != null ? old : "", value,
                    "manual", actor, "update", now, requestId);
        }
        jdbc.update("UPDATE assets SET updated_at=? WHERE id=?", now, assetId);
        return get(assetId);
    }

    /** 彻底删除纯人工建档资产并清理属性/标签/关系/变更/快照；返回是否清除了类型标杆。 */
    public boolean purge(long id) {
        Asset asset = get(id);
        if (asset == null) {
            throw new IllegalArgumentException("资产不存在");
        }
        if (asset.hasDiscovery()) {
            throw new IllegalStateException(
                    "该资产由采集自动发现（" + asset.naturalKey + "），删除后会被下一轮上报重建；如需从台账隐藏请改用「忽略」");
        }
        boolean baselineCleared = false;
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT type_key, asset_id FROM inspect_baselines WHERE type_key=? AND asset_id=?",
                    asset.typeKey, id);
            if (!rows.isEmpty()) {
                jdbc.update("DELETE FROM inspect_baselines WHERE type_key=?", asset.typeKey);
                baselineCleared = true;
            }
        } catch (RuntimeException ignored) {
            // 巡检表未创建时无需清标杆
        }
        try {
            jdbc.update("DELETE FROM snapshot_fields WHERE snapshot_id IN (SELECT id FROM snapshots WHERE asset_id=?)", id);
            jdbc.update("DELETE FROM snapshots WHERE asset_id=?", id);
        } catch (RuntimeException ignored) {
            // 快照表未创建时跳过
        }
        jdbc.update("DELETE FROM asset_attrs WHERE asset_id=?", id);
        jdbc.update("DELETE FROM asset_labels WHERE asset_id=?", id);
        jdbc.update("DELETE FROM asset_ignored WHERE asset_id=?", id);
        jdbc.update("DELETE FROM asset_seen WHERE asset_id=?", id);
        jdbc.update("DELETE FROM asset_changes WHERE asset_id=?", id);
        jdbc.update("DELETE FROM asset_links WHERE from_id=? OR to_id=?", id, id);
        jdbc.update("DELETE FROM assets WHERE id=?", id);
        return baselineCleared;
    }

    /** 读取配置项模型：类型 + 字段画像（按可见范围统计，不泄露属性值）。 */
    public List<Map<String, Object>> typeModels(AssetFilter scope, List<String> nodes) {
        AssetFilter f = scope == null ? new AssetFilter() : scope;
        Where where = assetWhere("a", f);

        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.query("SELECT a.type_key, COUNT(*) FROM assets a" + where.sql() + " GROUP BY a.type_key",
                rs -> {
                    counts.put(rs.getString(1), rs.getInt(2));
                }, where.args().toArray());

        Map<String, List<Map<String, Object>>> attrsByType = new LinkedHashMap<>();
        jdbc.query("""
                SELECT a.type_key, t.`key`, COUNT(DISTINCT a.id),
                       SUM(CASE WHEN t.source='discovery' THEN 1 ELSE 0 END),
                       SUM(CASE WHEN t.source='manual' THEN 1 ELSE 0 END)
                FROM assets a JOIN asset_attrs t ON t.asset_id=a.id
                """ + where.sql() + """
                 GROUP BY a.type_key, t.`key` ORDER BY a.type_key, t.`key` LIMIT 2000
                """, rs -> {
            Map<String, Object> stat = new LinkedHashMap<>();
            stat.put("key", rs.getString(2));
            stat.put("assets", rs.getInt(3));
            stat.put("discovery", rs.getInt(4));
            stat.put("manual", rs.getInt(5));
            attrsByType.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(stat);
        }, where.args().toArray());

        Map<String, Map<String, Object>> baselines = new LinkedHashMap<>();
        try {
            String sql = "SELECT b.type_key, b.asset_id, b.asset_key FROM inspect_baselines b"
                    + " JOIN assets a ON a.id=b.asset_id";
            List<Object> args = new ArrayList<>();
            if (nodes != null) {
                if (nodes.isEmpty()) {
                    sql += " WHERE 1=0";
                } else {
                    sql += " WHERE a.node IN (";
                    for (int i = 0; i < nodes.size(); i++) {
                        sql += i == 0 ? "?" : ",?";
                        args.add(nodes.get(i));
                    }
                    sql += ")";
                }
            }
            jdbc.query(sql, rs -> {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("assetId", rs.getLong("asset_id"));
                b.put("assetKey", rs.getString("asset_key"));
                baselines.put(rs.getString("type_key"), b);
            }, args.toArray());
        } catch (RuntimeException ignored) {
            // 巡检表未创建时无标杆
        }

        List<Map<String, Object>> typeRows = jdbc.query(
                "SELECT `key`, title, builtin, `schema` FROM asset_types ORDER BY `key`", (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("key", rs.getString("key"));
                    m.put("title", rs.getString("title"));
                    m.put("builtin", rs.getInt("builtin") != 0);
                    m.put("schemaRaw", rs.getString("schema"));
                    return m;
                });
        Map<String, Integer> rank = new LinkedHashMap<>();
        List<String> builtinOrder = List.of(TYPE_HOST, TYPE_MIDDLEWARE, TYPE_POD, TYPE_WORKLOAD,
                TYPE_SERVICE, TYPE_MIDDLEWARE_CLUSTER);
        for (int i = 0; i < builtinOrder.size(); i++) {
            rank.put(builtinOrder.get(i), i);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : typeRows) {
            String key = (String) row.get("key");
            int assetCount = counts.getOrDefault(key, 0);
            List<Map<String, Object>> stats = attrsByType.getOrDefault(key, new ArrayList<>());
            stats.sort((x, y) -> {
                int cx = ((Number) x.get("assets")).intValue();
                int cy = ((Number) y.get("assets")).intValue();
                if (cx != cy) {
                    return Integer.compare(cy, cx);
                }
                return String.valueOf(x.get("key")).compareTo(String.valueOf(y.get("key")));
            });
            boolean truncated = stats.size() > MAX_MODEL_ATTRS;
            if (truncated) {
                stats = new ArrayList<>(stats.subList(0, MAX_MODEL_ATTRS));
            }
            List<Map<String, Object>> attrViews = new ArrayList<>();
            List<String> keys = new ArrayList<>();
            for (Map<String, Object> st : stats) {
                int n = ((Number) st.get("assets")).intValue();
                Map<String, Object> av = new LinkedHashMap<>();
                av.put("key", st.get("key"));
                av.put("assets", n);
                av.put("coverage", assetCount > 0 ? (double) n / assetCount : 0.0);
                av.put("discovery", st.get("discovery"));
                av.put("manual", st.get("manual"));
                attrViews.add(av);
                keys.add(String.valueOf(st.get("key")));
            }
            AssetTypeSchema schema = AssetTypeSchema.decode((String) row.get("schemaRaw"));
            Map<String, Object> schemaView = new LinkedHashMap<>();
            schemaView.put("runtimeFields", schema.effectiveRuntimeFields());
            schemaView.put("runtimeFieldsDefault", schema.usesDefaultRuntimeFields());
            schemaView.put("focusFields", schema.focusFields == null ? List.of() : schema.focusFields);
            if (schema.attrMeta != null && !schema.attrMeta.isEmpty()) {
                schemaView.put("attrMeta", schema.attrMeta);
            }
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("key", key);
            model.put("title", row.get("title"));
            model.put("builtin", row.get("builtin"));
            model.put("ephemeral", EPHEMERAL_TYPES.contains(key));
            model.put("assets", assetCount);
            model.put("schema", schemaView);
            if (baselines.containsKey(key)) {
                model.put("baseline", baselines.get(key));
            }
            model.put("attrs", attrViews);
            if (truncated) {
                model.put("attrsTruncated", true);
            }
            List<List<String>> groups = AssetTypeSchema.synonymGroups(keys);
            if (!groups.isEmpty()) {
                model.put("synonymGroups", groups);
            }
            out.add(model);
        }
        out.sort((x, y) -> {
            String kx = String.valueOf(x.get("key"));
            String ky = String.valueOf(y.get("key"));
            Integer rx = rank.get(kx);
            Integer ry = rank.get(ky);
            if ((rx != null) != (ry != null)) {
                return rx != null ? -1 : 1;
            }
            if (rx != null && ry != null && !rx.equals(ry)) {
                return Integer.compare(rx, ry);
            }
            return kx.compareTo(ky);
        });
        return out;
    }

    /** 保存类型模型（只改 schema 列）；未知类型抛 TypeNotFoundException，非法内容抛 IllegalArgumentException。 */
    public void updateTypeModel(String typeKey, AssetTypeSchema raw) {
        String key = typeKey == null ? "" : typeKey.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("缺少资产类型");
        }
        if (!typeExists(key)) {
            throw new TypeNotFoundException("资产类型未注册: " + key);
        }
        AssetTypeSchema clean = AssetTypeSchema.validateAndClean(raw);
        int rows = jdbc.update("UPDATE asset_types SET `schema`=? WHERE `key`=?", clean.toJson(), key);
        if (rows == 0) {
            throw new TypeNotFoundException("资产类型未注册: " + key);
        }
    }

    /** 邻域遍历用的一条边（带两端 id）。 */
    private record LinkRow(long id, long fromId, long toId, String kind, String source, long createdAt) {
    }

    /**
     * 以某资产为中心做 depth 跳邻域遍历，返回节点（含跳数）、边与是否被上限截断。
     * 逐层 BFS，节点上限在每层立即生效；端点被挡在门外的边不进入结果。
     */
    public TopologyResult topologyAround(long rootId, int depth, int maxNodes) {
        int hops = depth <= 0 ? DEFAULT_TOPOLOGY_DEPTH : Math.min(depth, MAX_TOPOLOGY_DEPTH);
        int cap = maxNodes <= 0 ? DEFAULT_TOPOLOGY_NODES : Math.min(maxNodes, MAX_TOPOLOGY_NODES);
        Map<Long, Integer> depthOf = new LinkedHashMap<>();
        depthOf.put(rootId, 0);
        List<Long> frontier = new ArrayList<>();
        frontier.add(rootId);
        Map<Long, LinkRow> linkRows = new LinkedHashMap<>();
        boolean[] truncated = {false};

        for (int level = 0; level < hops && !frontier.isEmpty(); level++) {
            List<Long> next = new ArrayList<>();
            for (LinkRow r : linkRowsTouching(frontier)) {
                linkRows.putIfAbsent(r.id(), r);
                long[] ends = {r.fromId(), r.toId()};
                for (long id : ends) {
                    if (depthOf.containsKey(id)) {
                        continue;
                    }
                    if (depthOf.size() >= cap) {
                        truncated[0] = true;
                        continue;
                    }
                    depthOf.put(id, level + 1);
                    next.add(id);
                }
            }
            frontier = next;
        }

        Map<Long, Asset> byId = new LinkedHashMap<>();
        List<TopologyNode> nodes = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : depthOf.entrySet()) {
            Asset a = get(e.getKey());
            if (a == null) {
                continue;
            }
            byId.put(a.id, a);
            nodes.add(new TopologyNode(a, e.getValue(), a.id == rootId));
        }
        nodes.sort(Comparator
                .comparingInt(TopologyNode::depth)
                .thenComparing(n -> n.asset().typeKey)
                .thenComparing(n -> n.asset().naturalKey));

        List<TopologyEdge> edges = new ArrayList<>();
        for (LinkRow r : linkRows.values()) {
            Asset from = byId.get(r.fromId());
            Asset to = byId.get(r.toId());
            if (from == null || to == null) {
                continue;
            }
            edges.add(new TopologyEdge(r.fromId(), r.toId(), r.kind(), normalizeLinkSource(r.source())));
        }
        edges.sort(Comparator
                .comparing(TopologyEdge::kind)
                .thenComparing(e -> byId.get(e.fromId()).naturalKey)
                .thenComparing(e -> byId.get(e.toId()).naturalKey)
                .thenComparing(TopologyEdge::fromId)
                .thenComparing(TopologyEdge::toId));
        return new TopologyResult(rootId, hops, truncated[0], nodes, edges);
    }

    /** 查询与给定资产集合相关的全部边（出边与入边），按 id 稳定排序。 */
    private List<LinkRow> linkRowsTouching(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder(
                "SELECT id, from_id, to_id, kind, source, created_at FROM asset_links WHERE from_id IN (");
        List<Object> args = new ArrayList<>();
        sql.append(placeholders(ids.size())).append(") OR to_id IN (")
                .append(placeholders(ids.size())).append(") ORDER BY id");
        args.addAll(ids);
        args.addAll(ids);
        return jdbc.query(sql.toString(), (rs, i) -> new LinkRow(
                rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getLong(6)), args.toArray());
    }

    /** 生成 n 个逗号分隔的 SQL 占位符。 */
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

    /**
     * 按筛选取关系子图：先按条件选边、再取两端为节点。
     * 范围在 SQL 里对两端同时下推；返回符合筛选的边总数与是否被上限截断。
     */
    public TopologyGraph topologyByFilter(TopologyFilter flt) {
        TopologyFilter f = flt == null ? new TopologyFilter() : flt;
        int maxEdges = f.maxEdges <= 0 || f.maxEdges > MAX_TOPOLOGY_EDGES
                ? MAX_TOPOLOGY_EDGES : f.maxEdges;
        int maxNodes = f.maxNodes <= 0 || f.maxNodes > MAX_TOPOLOGY_NODES
                ? MAX_TOPOLOGY_NODES : f.maxNodes;
        String fromCond = scopeCond("f", f.scopeNodes, f.labelSelectors);
        String toCond = scopeCond("t", f.scopeNodes, f.labelSelectors);
        List<Object> args = new ArrayList<>(scopeArgs(f.scopeNodes, f.labelSelectors));
        args.addAll(scopeArgs(f.scopeNodes, f.labelSelectors));

        StringBuilder where = new StringBuilder(" WHERE 1=1").append(fromCond).append(toCond);
        if (f.kinds != null && !f.kinds.isEmpty()) {
            where.append(" AND l.kind IN (").append(placeholders(f.kinds.size())).append(")");
            args.addAll(f.kinds);
        }
        if (f.sources != null && !f.sources.isEmpty()) {
            where.append(" AND COALESCE(NULLIF(l.source,''),'discovery') IN (")
                    .append(placeholders(f.sources.size())).append(")");
            for (String s : f.sources) {
                args.add(normalizeLinkSource(s));
            }
        }
        if (f.types != null && !f.types.isEmpty()) {
            String ph = placeholders(f.types.size());
            where.append(" AND (f.type_key IN (").append(ph).append(") OR t.type_key IN (")
                    .append(ph).append("))");
            args.addAll(f.types);
            args.addAll(f.types);
        }
        if (f.nodes != null && !f.nodes.isEmpty()) {
            String ph = placeholders(f.nodes.size());
            where.append(" AND (f.node IN (").append(ph).append(") OR t.node IN (")
                    .append(ph).append("))");
            args.addAll(f.nodes);
            args.addAll(f.nodes);
        }
        String base = " FROM asset_links l JOIN assets f ON f.id=l.from_id"
                + " JOIN assets t ON t.id=l.to_id" + where;
        int total = countBy(jdbc, "SELECT COUNT(*)" + base, new ArrayList<>(args));

        List<Object> rowArgs = new ArrayList<>(args);
        rowArgs.add(maxEdges + 1);
        List<LinkRow> raw = jdbc.query(
                "SELECT l.id, l.from_id, l.to_id, l.kind, l.source, l.created_at" + base
                        + " ORDER BY l.id LIMIT ?",
                (rs, i) -> new LinkRow(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                        rs.getString(4), rs.getString(5), rs.getLong(6)),
                rowArgs.toArray());
        boolean truncated = raw.size() > maxEdges;
        if (truncated) {
            raw = new ArrayList<>(raw.subList(0, maxEdges));
        }
        List<Long> nodeIds = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (LinkRow e : raw) {
            for (long id : new long[]{e.fromId(), e.toId()}) {
                if (seen.contains(id)) {
                    continue;
                }
                if (nodeIds.size() >= maxNodes) {
                    truncated = true;
                    continue;
                }
                seen.add(id);
                nodeIds.add(id);
            }
        }
        Map<Long, Asset> byId = new LinkedHashMap<>();
        List<TopologyNode> nodes = new ArrayList<>();
        for (Long id : nodeIds) {
            Asset a = get(id);
            if (a == null) {
                continue;
            }
            byId.put(id, a);
            nodes.add(new TopologyNode(a, 0, false));
        }
        nodes.sort(Comparator
                .comparing((TopologyNode n) -> n.asset().typeKey)
                .thenComparing(n -> n.asset().naturalKey));
        List<TopologyEdge> edges = new ArrayList<>();
        for (LinkRow r : raw) {
            if (!byId.containsKey(r.fromId()) || !byId.containsKey(r.toId())) {
                continue;
            }
            edges.add(new TopologyEdge(r.fromId(), r.toId(), r.kind(), normalizeLinkSource(r.source())));
        }
        return new TopologyGraph(nodes, edges, total, truncated);
    }

    /**
     * 按操作关联 ID 查询本次操作改动的资产字段：跨资产、按发生顺序、范围在 SQL 下推。
     * requestId 为空直接拒绝；limit 上限 500，超出时显式标记截断。
     */
    public ChangesByRequestResult changesByRequest(String requestId, List<String> nodes,
                                                  List<LabelSelector> selectors, int limit) {
        String rid = requestId == null ? "" : requestId.trim();
        if (rid.isEmpty()) {
            throw new IllegalArgumentException("缺少 requestId");
        }
        int lim = limit <= 0 || limit > MAX_CHANGES_BY_REQUEST ? MAX_CHANGES_BY_REQUEST : limit;
        AssetFilter f = new AssetFilter();
        f.nodes = nodes;
        f.labelSelectors = selectors;
        f.ignored = IGNORED_WITH;
        Where w = assetWhere("a", f);
        List<Object> args = new ArrayList<>(w.args());
        args.add(rid);
        args.add(lim + 1);
        List<RequestChange> changes = jdbc.query(
                "SELECT c.id, c.asset_id, c.field, c.old_value, c.new_value, c.source, c.actor,"
                        + " c.kind, c.at, c.request_id, a.type_key, a.natural_key, a.name, a.node"
                        + " FROM asset_changes c JOIN assets a ON a.id=c.asset_id" + w.sql()
                        + " AND c.request_id=? ORDER BY c.at, c.id LIMIT ?",
                (rs, i) -> new RequestChange(rs.getLong(1), rs.getLong(2),
                        rs.getString(11), rs.getString(12), rs.getString(13), rs.getString(14),
                        rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getLong(9),
                        rs.getString(10)),
                args.toArray());
        boolean truncated = changes.size() > lim;
        if (truncated) {
            changes = new ArrayList<>(changes.subList(0, lim));
        }
        return new ChangesByRequestResult(changes, truncated);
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
    public record LinkGroup(String fromType, String kind, String toType, String source, int count,
                            String sampleFromKey, String sampleFromName,
                            String sampleToKey, String sampleToName) {
        /** 兼容报告聚合使用的简化构造（不带样本边）。 */
        public LinkGroup(String fromType, String kind, String toType, String source, int count) {
            this(fromType, kind, toType, source, count, "", "", "", "");
        }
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
                String key = sel.key() == null ? "" : sel.key();
                String value = sel.value() == null ? "" : sel.value();
                if (i > 0) parts.append(" OR ");
                // 管理标签以 asset_labels 为准；旧版 label.<key> 属性仅在未维护同名标签时兜底。
                parts.append("(EXISTS (SELECT 1 FROM asset_labels l WHERE l.asset_id=")
                        .append(alias).append(".id AND l.`key`=? AND l.`value`=?)")
                        .append(" OR (NOT EXISTS (SELECT 1 FROM asset_labels l0 WHERE l0.asset_id=")
                        .append(alias).append(".id AND l0.`key`=?)")
                        .append(" AND EXISTS (SELECT 1 FROM asset_attrs l WHERE l.asset_id=")
                        .append(alias).append(".id AND l.`key`=? AND l.`value`=?)))");
                args.add(key);
                args.add(value);
                args.add(key);
                args.add("label." + key);
                args.add(value);
            }
            q.append(" AND (").append(parts).append(")");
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
        return linkOverviewInternal(nodes, labels, false);
    }

    /** 关系总览（台账接口用）：按授权节点与业务标签范围裁剪。 */
    public LinkOverview linkOverview(List<String> nodes, List<LabelSelector> labels) {
        return linkOverviewInternal(nodes, labels, true);
    }

    /** 关系总览内部实现：两端范围下推，并可附带每组一条样本边。 */
    private LinkOverview linkOverviewInternal(List<String> nodes, List<LabelSelector> labels,
                                              boolean withSample) {
        String fromCond = scopeCond("f", nodes, labels);
        String toCond = scopeCond("t", nodes, labels);
        List<Object> fromArgs = scopeArgs(nodes, labels);
        List<Object> toArgs = scopeArgs(nodes, labels);

        List<Object> groupArgs = new ArrayList<>(fromArgs);
        groupArgs.addAll(toArgs);
        List<LinkGroup> groups = jdbc.query(
                "SELECT f.type_key, l.kind, t.type_key, l.source, COUNT(*) AS n, MIN(l.id) AS sid"
                        + " FROM asset_links l"
                        + " JOIN assets f ON f.id=l.from_id"
                        + " JOIN assets t ON t.id=l.to_id"
                        + " WHERE 1=1" + fromCond + toCond
                        + " GROUP BY f.type_key, l.kind, t.type_key, l.source"
                        + " ORDER BY COUNT(*) DESC, f.type_key, l.kind, t.type_key, l.source",
                (rs, i) -> new LinkGroup(rs.getString(1), rs.getString(2), rs.getString(3),
                        normalizeLinkSource(rs.getString(4)), rs.getInt(5),
                        "", "", "", ""),
                groupArgs.toArray());
        if (withSample && !groups.isEmpty()) {
            Map<String, String[]> byKey = new LinkedHashMap<>();
            List<Object> sampleArgs = new ArrayList<>(fromArgs);
            sampleArgs.addAll(toArgs);
            jdbc.query("SELECT f.type_key, l.kind, t.type_key, l.source,"
                    + " f.natural_key, f.name, t.natural_key, t.name"
                    + " FROM asset_links l"
                    + " JOIN assets f ON f.id=l.from_id"
                    + " JOIN assets t ON t.id=l.to_id"
                    + " WHERE 1=1" + fromCond + toCond
                    + " ORDER BY l.id", rs -> {
                String key = rs.getString(1) + "|" + rs.getString(2) + "|"
                        + rs.getString(3) + "|" + normalizeLinkSource(rs.getString(4));
                byKey.putIfAbsent(key, new String[]{
                        rs.getString(5) == null ? "" : rs.getString(5),
                        rs.getString(6) == null ? "" : rs.getString(6),
                        rs.getString(7) == null ? "" : rs.getString(7),
                        rs.getString(8) == null ? "" : rs.getString(8)});
            }, sampleArgs.toArray());
            List<LinkGroup> withSamples = new ArrayList<>();
            for (LinkGroup g : groups) {
                String[] s = byKey.get(g.fromType() + "|" + g.kind() + "|" + g.toType() + "|" + g.source());
                if (s == null) {
                    withSamples.add(g);
                } else {
                    withSamples.add(new LinkGroup(g.fromType(), g.kind(), g.toType(), g.source(), g.count(),
                            s[0], s[1], s[2], s[3]));
                }
            }
            groups = withSamples;
        }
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
