package com.inspur.beichen.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.KeyMaterial;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@Repository
public class AuditStore {

    public record ChainHead(long seq, String hash, String keyFp) {
    }

    public record VerifyReport(boolean ok, long total, long chained, long unchained,
                               long broken, long keyMismatch, String headHash, String keyFp,
                               List<String> problems) {
    }

    private static final ObjectMapper OM = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final byte[] key;
    private final String keyFp;

    @Autowired
    public AuditStore(JdbcTemplate jdbc, KeyMaterial keys) {
        this(jdbc, keys.auditKey(), keys.auditFingerprint());
    }

    public AuditStore(JdbcTemplate jdbc, byte[] key, String keyFp) {
        this.jdbc = jdbc;
        this.key = key;
        this.keyFp = keyFp == null ? "" : keyFp;
    }

    @Transactional
    public void record(AuditEvent e) {
        if (e.time == null) {
            e.time = Instant.now();
        }
        if (key == null || key.length == 0) {
            insert(e, 0, "", "", "");
            return;
        }
        ChainHead head = lockHead();
        long seq = head.seq() + 1;
        String prev = head.hash() == null ? "" : head.hash();
        String hash = digest(seq, prev, e);
        insert(e, seq, prev, hash, keyFp);
        jdbc.update("""
                INSERT INTO audit_chain(id, seq, hash, key_fingerprint, updated_ms)
                VALUES(1, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE seq=VALUES(seq), hash=VALUES(hash),
                  key_fingerprint=VALUES(key_fingerprint), updated_ms=VALUES(updated_ms)
                """, seq, hash, keyFp, System.currentTimeMillis());
    }

    private ChainHead lockHead() {
        try {
            return jdbc.queryForObject("SELECT seq, hash, key_fingerprint FROM audit_chain WHERE id = 1 FOR UPDATE",
                    (rs, i) -> new ChainHead(rs.getLong(1), rs.getString(2), rs.getString(3)));
        } catch (EmptyResultDataAccessException e) {
            return new ChainHead(0, "", "");
        }
    }

    private void insert(AuditEvent e, long seq, String prev, String hash, String fp) {
        jdbc.update("""
                INSERT INTO audit_events(time_ms, user_name, method, path, status, remote_ip, source_loc, succeeded,
                  category, action, detail, request_id, seq, prev_hash, hash, key_fp)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                e.time.toEpochMilli(), nz(e.user), nz(e.method), nz(e.path), e.status, nz(e.remoteIP),
                nz(e.sourceLocation), e.succeeded ? 1 : 0, nz(e.category), nz(e.action), nz(e.detail),
                nz(e.requestId), seq, prev, hash, fp);
    }

    public List<AuditEvent> list(int limit, String user, String category) {
        StringBuilder sql = new StringBuilder("""
                SELECT time_ms, user_name, method, path, status, remote_ip, source_loc, succeeded,
                       category, action, detail, request_id, seq, prev_hash, hash, key_fp
                FROM audit_events WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        if (user != null && !user.isBlank()) {
            sql.append(" AND user_name = ?");
            args.add(user);
        }
        if (category != null && !category.isBlank()) {
            sql.append(" AND category = ?");
            args.add(category);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit <= 0 ? 100 : limit, 1000)));
        return jdbc.query(sql.toString(), (rs, i) -> map(rs), args.toArray());
    }

    public long count(String user, String category) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM audit_events WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (user != null && !user.isBlank()) {
            sql.append(" AND user_name = ?");
            args.add(user);
        }
        if (category != null && !category.isBlank()) {
            sql.append(" AND category = ?");
            args.add(category);
        }
        Long n = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    private static AuditEvent map(java.sql.ResultSet rs) throws java.sql.SQLException {
        AuditEvent e = new AuditEvent();
        e.time = Instant.ofEpochMilli(rs.getLong("time_ms"));
        e.user = rs.getString("user_name");
        e.method = rs.getString("method");
        e.path = rs.getString("path");
        e.status = rs.getInt("status");
        e.remoteIP = rs.getString("remote_ip");
        e.sourceLocation = rs.getString("source_loc");
        e.succeeded = rs.getInt("succeeded") != 0;
        e.category = rs.getString("category");
        e.action = rs.getString("action");
        e.detail = rs.getString("detail");
        e.requestId = rs.getString("request_id");
        e.seq = rs.getLong("seq");
        e.prevHash = rs.getString("prev_hash");
        e.hash = rs.getString("hash");
        e.keyFp = rs.getString("key_fp");
        return e;
    }

    public VerifyReport verify() {
        List<AuditEvent> events = jdbc.query("""
                SELECT time_ms, user_name, method, path, status, remote_ip, source_loc, succeeded,
                       category, action, detail, request_id, seq, prev_hash, hash, key_fp
                FROM audit_events WHERE seq > 0 ORDER BY seq
                """, (rs, i) -> map(rs));
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM audit_events", Long.class);
        long unchained = jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE seq = 0", Long.class);
        long broken = 0;
        long keyMismatch = 0;
        List<String> problems = new ArrayList<>();
        String prev = "";
        String head = "";
        for (AuditEvent e : events) {
            if (!Objects.equals(prev, nz(e.prevHash))) {
                broken++;
                problems.add("seq=" + e.seq + " prev_hash 不连续");
            }
            if (!nz(e.keyFp).equals(nz(keyFp))) {
                keyMismatch++;
                problems.add("seq=" + e.seq + " 密钥指纹不匹配");
            } else if (key != null && !digest(e.seq, nz(e.prevHash), e).equals(nz(e.hash))) {
                broken++;
                problems.add("seq=" + e.seq + " 签名不匹配");
            }
            prev = e.hash;
            head = e.hash;
        }
        return new VerifyReport(broken == 0 && keyMismatch == 0, total, events.size(), unchained,
                broken, keyMismatch, head, keyFp, problems);
    }

    private String digest(long seq, String prev, AuditEvent e) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("seq", seq);
            payload.put("prev", prev);
            payload.put("timeMs", e.time.toEpochMilli());
            payload.put("user", nz(e.user));
            payload.put("method", nz(e.method));
            payload.put("path", nz(e.path));
            payload.put("status", e.status);
            payload.put("remoteIP", nz(e.remoteIP));
            payload.put("sourceLoc", nz(e.sourceLocation));
            payload.put("succeeded", e.succeeded);
            payload.put("category", nz(e.category));
            payload.put("action", nz(e.action));
            payload.put("detail", nz(e.detail));
            payload.put("requestID", nz(e.requestId));
            byte[] data = OM.writeValueAsBytes(payload);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (Exception ex) {
            throw new IllegalStateException("审计链签名失败", ex);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
