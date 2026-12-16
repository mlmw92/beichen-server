package com.inspur.beichen.audit;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.nginxaccess.GeoDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 审计接口：来源 IP 归属地补全与 CSV 导出。 */
class AuditControllerTest {

    private AuditStore audit;
    private AuditController controller;

    @BeforeEach
    void setUp() {
        audit = new AuditStore(TestDb.newJdbc(), null, "");
        controller = new AuditController(audit);
        controller.setGeoDb(new GeoDb(""));
    }

    private AuditEvent event(String remoteIp, String sourceLocation) {
        AuditEvent e = new AuditEvent();
        e.time = Instant.ofEpochMilli(1_700_000_000_000L);
        e.user = "admin";
        e.method = "POST";
        e.path = "/api/v1/assets";
        e.status = 200;
        e.remoteIP = remoteIp;
        e.sourceLocation = sourceLocation;
        e.succeeded = true;
        e.category = "assets";
        e.action = "post /api/v1/assets";
        e.detail = "";
        return e;
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventsEnrichSourceLocationFromRemoteIpWhenMissing() {
        audit.record(event("114.114.114.114", null));
        audit.record(event("8.8.8.8", "已有归属地"));

        Map<String, Object> body = controller.events(100, null, null);
        List<AuditEvent> events = (List<AuditEvent>) body.get("events");
        assertEquals(2, events.size());
        AuditEvent cn = events.stream().filter(e -> "114.114.114.114".equals(e.remoteIP)).findFirst().orElseThrow();
        assertEquals("中国 江苏 南京", cn.sourceLocation);
        AuditEvent existing = events.stream().filter(e -> "8.8.8.8".equals(e.remoteIP)).findFirst().orElseThrow();
        assertEquals("已有归属地", existing.sourceLocation, "已有归属地不被覆盖");
    }

    @Test
    void exportIncludesSourceLocationColumn() {
        audit.record(event("114.114.114.114", null));
        ResponseEntity<String> res = controller.export(100, null, null);
        assertEquals(200, res.getStatusCode().value());
        String csv = res.getBody();
        assertNotNull(csv);
        assertTrue(csv.startsWith("time,user,method,path,status,remoteIP,sourceLocation,succeeded,category,action,detail\n"));
        assertTrue(csv.contains("中国 江苏 南京"));
    }
}
