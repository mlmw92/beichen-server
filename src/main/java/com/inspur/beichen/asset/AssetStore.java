package com.inspur.beichen.asset;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.*;

@Repository
public class AssetStore {

    public static final String TYPE_HOST = "host";
    public static final String TYPE_MIDDLEWARE = "middleware-instance";

    private final JdbcTemplate jdbc;

    public AssetStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        ensureTypes();
    }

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

    public Asset upsertDiscovered(String typeKey, String naturalKey, String name, String node,
                                  Map<String, String> attrs) {
        long now = System.currentTimeMillis();
        Long id = findId(typeKey, naturalKey);
        if (id == null) {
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
            jdbc.update("UPDATE assets SET name=?, node=?, updated_at=? WHERE id=?",
                    name == null ? "" : name, node == null ? "" : node, now, id);
        }
        if (id == null) {
            return null;
        }
        if (attrs != null) {
            for (Map.Entry<String, String> e : attrs.entrySet()) {
                upsertAttr(id, e.getKey(), e.getValue(), "discovery", now);
            }
        }
        jdbc.update("""
                INSERT INTO asset_seen(asset_id, last_seen_at) VALUES(?,?)
                ON DUPLICATE KEY UPDATE last_seen_at=VALUES(last_seen_at)
                """, id, now);
        return get(id);
    }

    private void upsertAttr(long assetId, String key, String value, String source, long now) {
        String existingSource = null;
        try {
            existingSource = jdbc.queryForObject(
                    "SELECT source FROM asset_attrs WHERE asset_id=? AND `key`=? AND source='manual'",
                    String.class, assetId, key);
        } catch (EmptyResultDataAccessException ignored) {
        }
        if ("manual".equals(existingSource)) {
            return;
        }
        jdbc.update("""
                INSERT INTO asset_attrs(asset_id, `key`, `value`, source, updated_at, updated_by)
                VALUES(?,?,?,?,?,'')
                ON DUPLICATE KEY UPDATE `value`=VALUES(`value`), updated_at=VALUES(updated_at)
                """, assetId, key, value == null ? "" : value, source, now);
    }

    public Long findId(String typeKey, String naturalKey) {
        try {
            return jdbc.queryForObject("SELECT id FROM assets WHERE type_key=? AND natural_key=?",
                    Long.class, typeKey, naturalKey);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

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

    public Map<String, String> attrs(long id) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT `key`, `value` FROM asset_attrs WHERE asset_id=? ORDER BY `key`",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, id);
        return out;
    }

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

    public void ignore(long id, String reason, String actor) {
        jdbc.update("""
                INSERT INTO asset_ignored(asset_id, reason, ignored_by, ignored_at) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE reason=VALUES(reason), ignored_by=VALUES(ignored_by), ignored_at=VALUES(ignored_at)
                """, id, reason == null ? "" : reason, actor == null ? "" : actor, System.currentTimeMillis());
    }

    public void restore(long id) {
        jdbc.update("DELETE FROM asset_ignored WHERE asset_id=?", id);
    }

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
}
