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

/** 审计事件存储：写入时用 HMAC-SHA256 串联成哈希链，并支持完整性校验。 */
@Repository
public class AuditStore {

    /**
     * 审计链头。
     *
     * @param seq   最新事件序号
     * @param hash  最新事件哈希
     * @param keyFp 签名密钥指纹
     */
    public record ChainHead(long seq, String hash, String keyFp) {
    }

    /**
     * 审计链校验报告。
     *
     * @param ok          是否全部通过（无断链、无密钥不匹配）
     * @param total       事件总数
     * @param chained     已入链事件数
     * @param unchained   未入链事件数（seq=0）
     * @param broken      断链或签名不匹配数量
     * @param keyMismatch 密钥指纹不匹配数量
     * @param headHash    链尾哈希
     * @param keyFp       当前密钥指纹
     * @param problems    问题描述列表
     */
    public record VerifyReport(boolean ok, long total, long chained, long unchained,
                               long broken, long keyMismatch, String headHash, String keyFp,
                               List<String> problems) {
    }

    /** 审计摘要 JSON 序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 状态库 JdbcTemplate。 */
    private final JdbcTemplate jdbc;
    /** 审计链 HMAC 密钥；为空时事件不参与链。 */
    private final byte[] key;
    /** 密钥指纹。 */
    private final String keyFp;

    /** 从 KeyMaterial 获取审计密钥与指纹。 */
    @Autowired
    public AuditStore(JdbcTemplate jdbc, KeyMaterial keys) {
        this(jdbc, keys.auditKey(), keys.auditFingerprint());
    }

    /** 显式指定审计密钥与指纹（测试用）。 */
    public AuditStore(JdbcTemplate jdbc, byte[] key, String keyFp) {
        this.jdbc = jdbc;
        this.key = key;
        this.keyFp = keyFp == null ? "" : keyFp;
    }

    /**
     * 记录审计事件：未配置密钥时以 seq=0 直接入库；
     * 配置密钥时事务内锁定链头、计算哈希、插入事件并更新链头。
     */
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

    /** 以 FOR UPDATE 锁定链头行，保证并发写入时序号与哈希链串行推进；无记录时从 0 开始。 */
    private ChainHead lockHead() {
        try {
            return jdbc.queryForObject("SELECT seq, hash, key_fingerprint FROM audit_chain WHERE id = 1 FOR UPDATE",
                    (rs, i) -> new ChainHead(rs.getLong(1), rs.getString(2), rs.getString(3)));
        } catch (EmptyResultDataAccessException e) {
            return new ChainHead(0, "", "");
        }
    }

    /** 把事件字段写入 audit_events 表（null 字符串统一转为空串）。 */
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

    /** 按时间倒序查询审计事件；limit 限制在 1..1000，支持按用户和分类过滤。 */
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

    /** 统计满足过滤条件的审计事件数量。 */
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

    /** 把结果集当前行映射为 AuditEvent。 */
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

    /**
     * 按 seq 顺序重算整条审计链：检查 prev_hash 连续性、密钥指纹一致性，
     * 并在密钥可用时重新计算 HMAC 与存储 hash 比对。
     */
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

    /** 对事件固定字段集合做 HMAC 签名，字段以固定顺序序列化保证跨端一致。 */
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

    /** null 字符串转空串，避免序列化与比较出现差异。 */
    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
