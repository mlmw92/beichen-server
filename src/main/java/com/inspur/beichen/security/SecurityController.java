package com.inspur.beichen.security;

import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/**
 * 安全中心查询与合规矩阵导出接口。
 *
 * <p>列表与导出共用同一份节点范围过滤逻辑；受限身份只能看到范围内节点，
 * 且导出集合与列表集合完全一致。</p>
 */
@RestController
public class SecurityController {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(SecurityController.class);
    /** 合规矩阵导出最大主机数。 */
    static final int MAX_MATRIX_HOSTS = 2000;
    /** 合规矩阵导出最大单元格数。 */
    static final long MAX_MATRIX_CELLS = 200000;

    /** CSV 中检查时间格式。 */
    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 导出文件名时间格式。 */
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 安全存储。 */
    private final SecurityStore security;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 审计存储。 */
    private final AuditStore audit;
    /** 时钟。 */
    private final LongSupplier clock;
    /** IP 地理库（可选，用于补全安全事件来源归属地）。 */
    private com.inspur.beichen.nginxaccess.GeoDb geoDb;

    /** 创建 SecurityController 实例，接收SecurityStore、NodeRegistry、AuditStore。 */
    @Autowired
    public SecurityController(SecurityStore security, NodeRegistry nodes, AuditStore audit) {
        this(security, nodes, audit, System::currentTimeMillis);
    }

    /** 创建 SecurityController 实例，接收SecurityStore、NodeRegistry、AuditStore、LongSupplier。 */
    public SecurityController(SecurityStore security, NodeRegistry nodes, AuditStore audit, LongSupplier clock) {
        this.security = security;
        this.nodes = nodes;
        this.audit = audit;
        this.clock = clock;
    }

    /** 可选注入 IP 地理库。 */
    @Autowired(required = false)
    public void setGeoDb(com.inspur.beichen.nginxaccess.GeoDb geoDb) {
        this.geoDb = geoDb;
    }

    /** 返回安全中心摘要（平均基线评分、事件数、风险节点数、FIM 变更与基线主机数）。 */
    @GetMapping("/api/v1/security/summary")
    @RequirePermission("security:read")
    public ResponseEntity<?> summary(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        SecurityStore.SecuritySummary s = security.summary(clock);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("score", s.score);
        body.put("eventCount", s.eventCount);
        body.put("riskNodes", s.riskNodes);
        body.put("fimChanges", s.fimChanges);
        body.put("baselineHosts", s.baselineHosts);
        body.put("generatedAt", s.generatedAt);
        body.put("enabled", true);
        return ResponseEntity.ok(body);
    }

    /** 查询安全事件（可按分类/节点过滤），按节点权限过滤并补全节点 IP。 */
    @GetMapping("/api/v1/security/events")
    @RequirePermission("security:read")
    public ResponseEntity<?> events(
            @RequestParam(required = false) String limit,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String node,
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        int limitValue;
        try {
            limitValue = limit == null || limit.isBlank() ? 0 : Integer.parseInt(limit.trim());
        } catch (NumberFormatException e) {
            limitValue = 0;
        }
        if (limitValue <= 0 || limitValue > 1000) {
            limitValue = 100;
        }
        String cat = normalizeSecurityFilter(category);
        String nodeFilter = normalizeSecurityFilter(node);
        List<SecurityEvent> events = security.events(limitValue, cat, nodeFilter);
        List<SecurityEvent> visible = new ArrayList<>();
        for (SecurityEvent e : events) {
            if (!isNodeVisible(principal, e.node)) {
                continue;
            }
            if ((e.nodeIp == null || e.nodeIp.isEmpty()) && e.node != null && !e.node.isEmpty()) {
                Node nd = nodes.get(e.node).orElse(null);
                if (nd != null && nd.ip != null && !nd.ip.isEmpty()) {
                    e.nodeIp = nd.ip;
                }
            }
            // 归属地为空时按来源 IP 经 ip2region 补全；已有值不覆盖
            if (geoDb != null && (e.sourceLocation == null || e.sourceLocation.isEmpty())
                    && e.sourceIp != null && !e.sourceIp.isEmpty()) {
                String loc = geoDb.compactLocation(e.sourceIp);
                if (loc != null && !loc.isEmpty()) {
                    e.sourceLocation = loc;
                }
            }
            visible.add(e);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("events", visible);
        body.put("enabled", true);
        return ResponseEntity.ok(body);
    }

    /** 归一化前端筛选值：空值/“全部”类占位值统一为空串表示不过滤。 */
    static String normalizeSecurityFilter(String v) {
        if (v == null) {
            return "";
        }
        String trimmed = v.strip();
        return switch (trimmed) {
            case "", "undefined", "null", "all", "ALL", "all_categories", "全部", "所有", "*", "any", "none" -> "";
            default -> trimmed;
        };
    }

    /** 返回可见节点的安全基线列表。 */
    @GetMapping("/api/v1/security/baselines")
    @RequirePermission("security:read")
    public ResponseEntity<?> baselines(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<SecurityBaseline> baselines = visibleBaselines(principal);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("baselines", baselines);
        body.put("enabled", true);
        return ResponseEntity.ok(body);
    }

    /** 当前身份可见的安全基线（列表与导出共用，并补全 IP 与节点别名）。 */
    private List<SecurityBaseline> visibleBaselines(AuthPrincipal principal) {
        List<SecurityBaseline> out = new ArrayList<>();
        for (SecurityBaseline b : security.baselines()) {
            if (!isNodeVisible(principal, b.node)) {
                continue;
            }
            Node nd = b.node == null ? null : nodes.get(b.node).orElse(null);
            if ((b.nodeIp == null || b.nodeIp.isEmpty()) && nd != null && nd.ip != null) {
                b.nodeIp = nd.ip;
            }
            b.displayName = nd == null || nd.displayName == null ? "" : nd.displayName;
            out.add(b);
        }
        return out;
    }

    /**
     * 导出合规矩阵 CSV（UTF-8 BOM）：行=主机、列=检查项，检查项并集按 key 排序；
     * 超规模上限返回 400，单元格做公式注入消毒，并记录导出审计。
     */
    @GetMapping("/api/v1/security/baselines/export")
    @RequirePermission("security:export")
    public ResponseEntity<?> exportBaselines(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal,
            HttpServletRequest request) {
        List<SecurityBaseline> baselines = visibleBaselines(principal);
        if (baselines.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "还没有安全基线数据可导出：请确认 Agent 已上报安全基线"));
        }
        Map<String, String> names = new LinkedHashMap<>();
        TreeSet<String> keySet = new TreeSet<>();
        for (SecurityBaseline b : baselines) {
            if (b.items == null) {
                continue;
            }
            for (SecurityBaselineItem it : b.items) {
                if (it == null) {
                    continue;
                }
                String key = it.key == null ? "" : it.key;
                keySet.add(key);
                String current = names.get(key);
                if (current == null || current.isEmpty()) {
                    names.put(key, it.name == null ? "" : it.name);
                }
            }
        }
        List<String> keys = new ArrayList<>(keySet);
        String limitError = matrixLimitError(baselines.size(), keys.size());
        if (limitError != null && !limitError.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", limitError));
        }

        List<String> header = new ArrayList<>(List.of("节点", "显示名", "IP", "评分", "检查时间"));
        header.addAll(matrixHeader(keys, names));
        StringBuilder csv = new StringBuilder();
        appendCsvRow(csv, header);
        for (SecurityBaseline b : baselines) {
            List<String> row = new ArrayList<>();
            row.add(b.node == null ? "" : b.node);
            row.add(b.displayName == null ? "" : b.displayName);
            row.add(b.nodeIp == null ? "" : b.nodeIp);
            row.add(formatScore(b.score));
            row.add(formatCSVTime(b.checkedAt));
            for (String key : keys) {
                row.add(matrixCell(b, key));
            }
            appendCsvRow(csv, row);
        }

        LocalDateTime fileTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.getAsLong()),
                ZoneId.systemDefault());
        String filename = "compliance-matrix-" + FILE_TIME.format(fileTime) + ".csv";
        byte[] payload = csv.toString().getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[payload.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(payload, 0, withBom, 3, payload.length);

        if (audit != null) {
            try {
                AuditEvent e = new AuditEvent();
                e.user = principal == null || principal.username() == null ? "" : principal.username();
                e.method = request == null ? "GET" : request.getMethod();
                e.path = request == null ? "/api/v1/security/baselines/export" : request.getRequestURI();
                e.status = 200;
                e.remoteIP = request == null || request.getRemoteAddr() == null ? "" : request.getRemoteAddr();
                e.succeeded = true;
                e.category = "security";
                e.action = "export";
                e.detail = "导出合规矩阵 " + baselines.size() + " 台 × " + keys.size() + " 项";
                audit.record(e);
            } catch (RuntimeException ignored) {
                // 审计失败不阻断导出
            }
        }
        LOG.info("已导出合规矩阵: hosts={}, checks={}", baselines.size(), keys.size());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .header("Content-Disposition", "attachment; filename=" + filename)
                .body(withBom);
    }

    /** 矩阵规模超限时返回给用户看的报文；空串表示通过。 */
    static String matrixLimitError(int hosts, int checks) {
        long cells = (long) hosts * checks;
        if (hosts <= MAX_MATRIX_HOSTS && cells <= MAX_MATRIX_CELLS) {
            return "";
        }
        return "矩阵规模 " + hosts + " 台 × " + checks + " 项 = " + cells
                + " 格，超过单次导出上限（" + MAX_MATRIX_HOSTS + " 台 / " + MAX_MATRIX_CELLS
                + " 格）：请先按分组缩小范围";
    }

    /** 构造矩阵表头：有名称时显示「名称(key)」，否则仅 key。 */
    private static List<String> matrixHeader(List<String> keys, Map<String, String> names) {
        List<String> out = new ArrayList<>(keys.size());
        for (String k : keys) {
            String n = names.get(k);
            n = n == null ? "" : n.strip();
            out.add(n.isEmpty() ? k : n + "(" + k + ")");
        }
        return out;
    }

    /** 取主机在某检查项上的单元格文本（通过/未通过/空）。 */
    private static String matrixCell(SecurityBaseline b, String key) {
        if (b.items == null) {
            return "";
        }
        for (SecurityBaselineItem it : b.items) {
            if (it != null && key.equals(it.key == null ? "" : it.key)) {
                return it.pass ? "通过" : "未通过";
            }
        }
        return "";
    }

    /** 格式化评分（保留必要小数位，特殊值输出 NaN/±Inf）。 */
    static String formatScore(double score) {
        if (Double.isNaN(score)) {
            return "NaN";
        }
        if (Double.isInfinite(score)) {
            return score > 0 ? "+Inf" : "-Inf";
        }
        return BigDecimal.valueOf(score).stripTrailingZeros().toPlainString();
    }

    /** 格式化毫秒时间为本地时间字符串（非正值输出空串）。 */
    static String formatCSVTime(long ms) {
        if (ms <= 0) {
            return "";
        }
        return CSV_TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault()));
    }

    /** 公式注入消毒：以 = + - @ Tab CR 开头的单元格前置单引号。 */
    static String sanitizeCSVCell(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        char first = s.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + s;
        }
        return s;
    }

    /** CSV 字段转义（含逗号、引号或换行时加双引号并转义引号）。 */
    private static String escapeCSVCell(String s) {
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /** 追加一行 CSV（先做公式注入消毒再转义）。 */
    private static void appendCsvRow(StringBuilder csv, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                csv.append(',');
            }
            csv.append(escapeCSVCell(sanitizeCSVCell(cells.get(i))));
        }
        csv.append('\n');
    }

    /** 返回可见节点的护栏组合风险列表。 */
    @GetMapping("/api/v1/security/guard-risks")
    @RequirePermission("security:read")
    public ResponseEntity<?> guardRisks(
            @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal principal) {
        List<GuardRiskState> states = new ArrayList<>();
        for (GuardRiskState s : security.listGuardRisks()) {
            if (isNodeVisible(principal, s.node)) {
                states.add(s);
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>(states.size());
        for (GuardRiskState s : states) {
            Node nd = s.node == null ? null : nodes.get(s.node).orElse(null);
            List<Map<String, Object>> risks = new ArrayList<>();
            if (s.risks != null) {
                for (GuardRisk r : s.risks) {
                    GuardRisk risk = r == null ? new GuardRisk() : r.normalized();
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("kind", risk.kind);
                    row.put("allowedDir", risk.allowedDir);
                    row.put("exposed", risk.exposed);
                    row.put("unit", risk.unit);
                    row.put("description", risk.describe());
                    risks.add(row);
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("node", s.node);
            row.put("displayName", nd == null || nd.displayName == null ? "" : nd.displayName);
            row.put("nodeIp", nd == null || nd.ip == null ? "" : nd.ip);
            row.put("reported", s.reported);
            row.put("reportedAt", s.reportedAt);
            row.put("risks", risks);
            rows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodes", rows);
        body.put("enabled", true);
        return ResponseEntity.ok(body);
    }

    /** 判断节点是否对主体可见。 */
    private boolean isNodeVisible(AuthPrincipal p, String node) {
        if (p == null || p.isGlobal()) {
            return true;
        }
        if (node == null || node.isEmpty()) {
            return false;
        }
        Node nd = nodes.get(node).orElse(null);
        return nd != null && p.canAccessGroup(nd.group);
    }
}
