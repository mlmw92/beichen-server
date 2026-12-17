package com.inspur.beichen.audit;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.nginxaccess.GeoDb;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 审计日志接口：查询、哈希链校验与 CSV 导出。 */
@RestController
public class AuditController {

    /** 审计事件存储。 */
    private final AuditStore audit;
    /** IP 地理库（可选，用于补全来源归属地）。 */
    private GeoDb geoDb;

    /** 注入审计存储。 */
    public AuditController(AuditStore audit) {
        this.audit = audit;
    }

    /** 可选注入 IP 地理库。 */
    @Autowired(required = false)
    public void setGeoDb(GeoDb geoDb) {
        this.geoDb = geoDb;
    }

    /** 来源归属地为空时按 remoteIP 经地理库补全；已有值不覆盖。 */
    private void enrichLocation(AuditEvent e) {
        if (geoDb == null || e == null) {
            return;
        }
        if ((e.sourceLocation == null || e.sourceLocation.isEmpty())
                && e.remoteIP != null && !e.remoteIP.isEmpty()) {
            String loc = geoDb.compactLocation(e.remoteIP);
            if (loc != null && !loc.isEmpty()) {
                e.sourceLocation = loc;
            }
        }
    }

    /** 查询审计事件列表与总数，支持按用户、分类过滤，limit 由存储层限制在 1..1000。 */
    @GetMapping("/api/v1/audit/events")
    @RequirePermission("audit:read")
    public Map<String, Object> events(@RequestParam(defaultValue = "100") int limit,
                                      @RequestParam(required = false) String user,
                                      @RequestParam(required = false) String category) {
        List<AuditEvent> events = audit.list(limit, user, category);
        for (AuditEvent e : events) {
            enrichLocation(e);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("events", events);
        body.put("total", audit.count(user, category));
        return body;
    }

    /** 校验审计哈希链完整性与密钥指纹是否匹配。 */
    @GetMapping("/api/v1/audit/verify")
    @RequirePermission("audit:read")
    public Map<String, Object> verify() {
        AuditStore.VerifyReport report = audit.verify();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", true);
        body.put("mode", "hmac-chain");
        body.put("ok", report.ok());
        body.put("total", report.total());
        body.put("chained", report.chained());
        body.put("unchained", report.unchained());
        body.put("broken", report.broken());
        body.put("keyMismatch", report.keyMismatch());
        body.put("headHash", report.headHash());
        body.put("keyFingerprint", report.keyFp());
        body.put("problems", report.problems());
        // 前端审计页按 Go 版契约读取以下字段：覆盖区间、不可验条数、结构化断点与裁剪区间
        body.put("verifiedFrom", report.verifiedFrom());
        body.put("verifiedTo", report.verifiedTo());
        body.put("rowsChecked", report.chained());
        body.put("unchainedRows", report.unchained());
        body.put("keyMismatchRows", report.keyMismatch());
        body.put("breaks", report.breaks().stream().map(b -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("seq", b.seq());
            item.put("reason", b.reason());
            item.put("detail", b.detail());
            return item;
        }).toList());
        body.put("prunedSegments", report.prunedSegments().stream().map(s -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("from", s.from());
            item.put("to", s.to());
            item.put("headHash", s.headHash());
            item.put("rows", s.rows());
            item.put("macValid", s.macValid());
            return item;
        }).toList());
        return body;
    }

    /** 导出审计事件为 CSV 附件，字段按 RFC 4180 规则转义。 */
    @GetMapping(value = "/api/v1/audit/export", produces = "text/csv;charset=UTF-8")
    @RequirePermission("audit:export")
    public ResponseEntity<String> export(@RequestParam(defaultValue = "2000") int limit,
                                         @RequestParam(required = false) String user,
                                         @RequestParam(required = false) String category) {
        StringBuilder csv = new StringBuilder(
                "time,user,method,path,status,remoteIP,sourceLocation,succeeded,category,action,detail\n");
        for (AuditEvent e : audit.list(limit, user, category)) {
            enrichLocation(e);
            csv.append(csv(e.time == null ? "" : e.time.toString())).append(',')
                    .append(csv(e.user)).append(',')
                    .append(csv(e.method)).append(',')
                    .append(csv(e.path)).append(',')
                    .append(e.status).append(',')
                    .append(csv(e.remoteIP)).append(',')
                    .append(csv(e.sourceLocation)).append(',')
                    .append(e.succeeded).append(',')
                    .append(csv(e.category)).append(',')
                    .append(csv(e.action)).append(',')
                    .append(csv(e.detail)).append('\n');
        }
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=audit-events.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.toString());
    }

    /** CSV 字段转义：含逗号、引号或换行时用双引号包裹并转义内部引号。 */
    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
