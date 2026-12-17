package com.inspur.beichen.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.KeyMaterial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** 审计事件存储：写入时用 HMAC-SHA256 串联成哈希链，并支持完整性校验与保留裁剪。 */
@Repository
public class AuditStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(AuditStore.class);
    /** 审计表兜底条数上限（时间保留之外的磁盘安全网，与 Go 版一致）。 */
    public static final int MAX_ROWS = 500_000;
    /** 合法裁剪区间记录表 DDL（与 Go 版 audit_pruned 同结构）。 */
    private static final String CREATE_PRUNED_TABLE = "CREATE TABLE IF NOT EXISTS audit_pruned ("
            + "from_seq BIGINT NOT NULL DEFAULT 0,"
            + "to_seq BIGINT NOT NULL DEFAULT 0,"
            + "head_hash VARCHAR(64) NOT NULL DEFAULT '',"
            + "`rows` INT NOT NULL DEFAULT 0,"
            + "pruned_ms BIGINT NOT NULL DEFAULT 0,"
            + "mac VARCHAR(64) NOT NULL DEFAULT '')";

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
     * 审计链校验发现的结构化断点，供前端逐条展示。
     *
     * @param seq    出问题的审计事件序号
     * @param reason 机器可读原因：hash-mismatch / unattributable-gap / key-mismatch 等
     * @param detail 面向操作者的中文说明
     */
    public record VerifyBreak(long seq, String reason, String detail) {
    }

    /**
     * 校验报告中暴露的裁剪区间信息。
     *
     * @param from     起始序号
     * @param to       结束序号
     * @param headHash 区间末条哈希
     * @param rows     裁剪条数
     * @param macValid 裁剪记录签名是否有效
     */
    public record PrunedSegmentInfo(long from, long to, String headHash, int rows, boolean macValid) {
    }

    /**
     * 审计链校验报告。
     *
     * @param ok             是否全部通过（无断链、无密钥不匹配）
     * @param total          事件总数
     * @param chained        已入链事件数
     * @param unchained      未入链事件数（seq=0）
     * @param broken         断链或签名不匹配数量
     * @param keyMismatch    密钥指纹不匹配数量
     * @param headHash       链尾哈希
     * @param keyFp          当前密钥指纹
     * @param problems       问题描述列表
     * @param verifiedFrom   本次校验覆盖的首个序号（无事件时为 0）
     * @param verifiedTo     本次校验覆盖的末个序号（无事件时为 0）
     * @param breaks         结构化断点列表
     * @param prunedSegments 裁剪区间列表（含签名有效性）
     */
    public record VerifyReport(boolean ok, long total, long chained, long unchained,
                               long broken, long keyMismatch, String headHash, String keyFp,
                               List<String> problems, long verifiedFrom, long verifiedTo,
                               List<VerifyBreak> breaks, List<PrunedSegmentInfo> prunedSegments) {
    }

    /** 审计摘要 JSON 序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 状态库 JdbcTemplate。 */
    private final JdbcTemplate jdbc;
    /** 审计链 HMAC 密钥；为空时事件不参与链。 */
    private final byte[] key;
    /** 密钥指纹。 */
    private final String keyFp;
    /** 裁剪事务模板；数据源不可用时为 null（退化为直接删除）。 */
    private final TransactionTemplate txTemplate;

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
        DataSource ds = jdbc == null ? null : jdbc.getDataSource();
        this.txTemplate = ds == null ? null : new TransactionTemplate(new DataSourceTransactionManager(ds));
        // 裁剪区间表由存储自建，避免升级时依赖外部迁移脚本；失败只告警
        try {
            jdbc.execute(CREATE_PRUNED_TABLE);
        } catch (RuntimeException e) {
            LOG.warn("创建 audit_pruned 表失败（如状态库用户无建表权限，请手工建表）", e);
        }
    }

    /**
     * 记录审计事件：未配置密钥时以 seq=0 直接入库；
     * 配置密钥时事务内锁定链头、计算哈希、插入事件并更新链头。
     */
    @Transactional
    public synchronized void record(AuditEvent e) {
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
     *
     * <p>合法裁剪掉的链区间记在 {@code audit_pruned} 中并带 HMAC 签名：
     * 跨越缺口的行必须能与有效裁剪记录的末条 hash 对上，否则判定为断链；
     * 裁剪记录签名无效同样视为异常。</p>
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
        List<VerifyBreak> breaks = new ArrayList<>();
        List<PrunedSegmentInfo> prunedInfos = new ArrayList<>();
        boolean chainEnabled = key != null && key.length > 0;
        List<PrunedSeg> validSegs = new ArrayList<>();
        if (chainEnabled) {
            for (PrunedSeg seg : loadPrunedSegments()) {
                boolean valid = seg.macValid(key);
                prunedInfos.add(new PrunedSegmentInfo(seg.fromSeq, seg.toSeq, seg.headHash, seg.rows, valid));
                if (valid) {
                    validSegs.add(seg);
                } else {
                    broken++;
                    problems.add("裁剪记录 [" + seg.fromSeq + "," + seg.toSeq + "] 签名无效");
                    breaks.add(new VerifyBreak(seg.toSeq, "pruned-segment-mac-mismatch",
                            "裁剪记录 [" + seg.fromSeq + "," + seg.toSeq + "] 签名无效"));
                }
            }
        }
        String prevHash = "";
        long prevSeq = 0;
        boolean first = true;
        String head = "";
        for (AuditEvent e : events) {
            if (!nz(e.keyFp).equals(nz(keyFp))) {
                keyMismatch++;
                problems.add("seq=" + e.seq + " 密钥指纹不匹配");
                breaks.add(new VerifyBreak(e.seq, "key-mismatch", "该行由其他密钥签名，无法用当前密钥验证"));
                prevHash = e.hash;
                prevSeq = e.seq;
                first = false;
                continue;
            }
            if (chainEnabled && !digest(e.seq, nz(e.prevHash), e).equals(nz(e.hash))) {
                broken++;
                problems.add("seq=" + e.seq + " 签名不匹配");
                breaks.add(new VerifyBreak(e.seq, "hash-mismatch", "这一行的内容与签名对不上"));
                prevHash = e.hash;
                prevSeq = e.seq;
                first = false;
                continue;
            }
            if (first) {
                if (!nz(e.prevHash).isEmpty() && !matchesPrunedHead(validSegs, e.seq - 1, e.prevHash)) {
                    broken++;
                    problems.add("seq=" + e.seq + " prev_hash 不连续");
                    breaks.add(new VerifyBreak(e.seq, "unattributable-gap",
                            "第 1.." + (e.seq - 1) + " 条不见了，且不在任何合法裁剪记录里"));
                }
            } else if (e.seq == prevSeq + 1) {
                if (!nz(e.prevHash).equals(nz(prevHash))) {
                    broken++;
                    problems.add("seq=" + e.seq + " prev_hash 不连续");
                    breaks.add(new VerifyBreak(e.seq, "prev-hash-mismatch",
                            "第 " + e.seq + " 条的 prev_hash 与上一条不连续"));
                }
            } else {
                PrunedSeg cover = coveringSegment(validSegs, prevSeq + 1, e.seq - 1);
                if (cover == null) {
                    broken++;
                    problems.add("seq=" + e.seq + " prev_hash 不连续");
                    breaks.add(new VerifyBreak(e.seq, "unattributable-gap",
                            "第 " + (prevSeq + 1) + ".." + (e.seq - 1) + " 条不见了，且不在任何合法裁剪记录里"));
                } else if (cover.toSeq == e.seq - 1 && !cover.headHash.equals(nz(e.prevHash))) {
                    broken++;
                    problems.add("seq=" + e.seq + " prev_hash 不连续");
                    breaks.add(new VerifyBreak(e.seq, "unattributable-gap",
                            "第 " + e.seq + " 条跨越裁剪区间，但 prev_hash 与裁剪末条 hash 不一致"));
                }
            }
            prevHash = e.hash;
            prevSeq = e.seq;
            first = false;
            head = e.hash;
        }
        long verifiedFrom = events.isEmpty() ? 0 : events.get(0).seq;
        long verifiedTo = events.isEmpty() ? 0 : events.get(events.size() - 1).seq;
        return new VerifyReport(broken == 0 && keyMismatch == 0, total, events.size(), unchained,
                broken, keyMismatch, head, keyFp, problems, verifiedFrom, verifiedTo, breaks, prunedInfos);
    }

    /** 删除早于 beforeMs 的审计事件，返回删除条数（链启用时同步记录合法裁剪区间）。 */
    public int prune(long beforeMs) {
        if (beforeMs <= 0) {
            return 0;
        }
        return pruneWhere("time_ms < ?", beforeMs);
    }

    /**
     * 把审计表裁到最多 max 行，返回删除条数（兜底条数上限）。
     * 按 seq 最新保留、删除更早的前缀；seq=0 的未入链历史排在最后优先裁剪。
     */
    public int pruneRows(int max) {
        if (max <= 0) {
            return 0;
        }
        return pruneWhere("id NOT IN (SELECT id FROM (SELECT id FROM audit_events ORDER BY seq DESC, id DESC LIMIT ?) t)",
                max);
    }

    /**
     * 按条件删除审计行，并在同一事务内记录被删链区间（seq > 0）的起止与末条 hash。
     * 未配置链密钥时直接删除，不伪造裁剪记录。
     */
    private synchronized int pruneWhere(String where, Object... args) {
        if (key == null || key.length == 0 || txTemplate == null) {
            return jdbc.update("DELETE FROM audit_events WHERE " + where, args);
        }
        Integer deleted = txTemplate.execute(status -> {
            long[] range = new long[]{0, 0, 0};
            jdbc.query("SELECT MIN(seq), MAX(seq), COUNT(*) FROM audit_events WHERE " + where + " AND seq > 0",
                    rs -> {
                        range[0] = rs.getLong(1);
                        range[1] = rs.getLong(2);
                        range[2] = rs.getLong(3);
                    }, args);
            String headHash = "";
            if (range[2] > 0 && range[1] > 0) {
                List<String> hashes = jdbc.query("SELECT hash FROM audit_events WHERE seq = ?",
                        (rs, i) -> rs.getString(1), range[1]);
                if (!hashes.isEmpty() && hashes.get(0) != null) {
                    headHash = hashes.get(0);
                }
            }
            int rows = jdbc.update("DELETE FROM audit_events WHERE " + where, args);
            if (range[2] > 0 && range[1] > 0) {
                long prunedMs = System.currentTimeMillis();
                int count = (int) range[2];
                jdbc.update("INSERT INTO audit_pruned(from_seq, to_seq, head_hash, `rows`, pruned_ms, mac) "
                                + "VALUES(?,?,?,?,?,?)",
                        range[0], range[1], headHash, count, prunedMs,
                        prunedMac(key, range[0], range[1], headHash, count, prunedMs));
            }
            return rows;
        });
        return deleted == null ? 0 : deleted;
    }

    /** 裁剪区间记录（含签名校验）。 */
    private record PrunedSeg(long fromSeq, long toSeq, String headHash, int rows,
                             long prunedMs, String mac) {
        /** 校验本裁剪记录自身的 HMAC 签名是否有效。 */
        boolean macValid(byte[] secret) {
            String expected = prunedMac(secret, fromSeq, toSeq, headHash, rows, prunedMs);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    nz(mac).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 读取全部裁剪区间记录；表不存在或读取失败时返回空列表。 */
    private List<PrunedSeg> loadPrunedSegments() {
        try {
            return jdbc.query("SELECT from_seq, to_seq, head_hash, `rows`, pruned_ms, mac "
                            + "FROM audit_pruned ORDER BY from_seq",
                    (rs, i) -> new PrunedSeg(rs.getLong(1), rs.getLong(2), nz(rs.getString(3)),
                            rs.getInt(4), rs.getLong(5), nz(rs.getString(6))));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 判断是否存在一条有效裁剪记录以给定 seq 结束且末条 hash 匹配。 */
    private static boolean matchesPrunedHead(List<PrunedSeg> segs, long toSeq, String prevHash) {
        for (PrunedSeg seg : segs) {
            if (seg.toSeq == toSeq && seg.headHash.equals(nz(prevHash))) {
                return true;
            }
        }
        return false;
    }

    /** 查找覆盖 [from, to] 区间的有效裁剪记录。 */
    private static PrunedSeg coveringSegment(List<PrunedSeg> segs, long from, long to) {
        for (PrunedSeg seg : segs) {
            if (seg.fromSeq <= from && seg.toSeq >= to) {
                return seg;
            }
        }
        return null;
    }

    /** 计算裁剪区间记录的 HMAC 签名（覆盖全部字段）。 */
    private static String prunedMac(byte[] secret, long fromSeq, long toSeq, String headHash,
                                    int rows, long prunedMs) {
        try {
            String payload = fromSeq + "|" + toSeq + "|" + headHash + "|" + rows + "|" + prunedMs;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("裁剪记录签名失败", e);
        }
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
