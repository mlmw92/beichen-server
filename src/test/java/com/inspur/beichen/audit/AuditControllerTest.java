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

    @Test
    @SuppressWarnings("unchecked")
    void verifyExposesFieldsExpectedByAuditView() {
        var jdbc = TestDb.newJdbc();
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        AuditStore chained = new AuditStore(jdbc, key, "testfp");
        chained.record(event("127.0.0.1", null));
        chained.record(event("127.0.0.1", null));
        chained.record(event("127.0.0.1", null));
        jdbc.update("DELETE FROM audit_events WHERE seq=2");

        Map<String, Object> body = new AuditController(chained).verify();

        assertEquals(true, body.get("enabled"));
        assertEquals(1, ((Number) body.get("verifiedFrom")).intValue());
        assertEquals(3, ((Number) body.get("verifiedTo")).intValue());
        assertEquals(2, ((Number) body.get("rowsChecked")).intValue());
        assertEquals(0, ((Number) body.get("unchainedRows")).intValue());
        assertEquals(0, ((Number) body.get("keyMismatchRows")).intValue());
        List<Map<String, Object>> breaks = (List<Map<String, Object>>) body.get("breaks");
        assertEquals(1, breaks.size());
        assertEquals(3, ((Number) breaks.get(0).get("seq")).intValue());
        assertEquals("unattributable-gap", breaks.get(0).get("reason"));
        assertTrue(String.valueOf(breaks.get(0).get("detail")).contains("2"));
        assertTrue(((List<?>) body.get("prunedSegments")).isEmpty());
    }
}
