package com.inspur.beichen.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.selfmon.SelfMonitor;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 就绪探针：时序库、状态库与告警评估三项检查，任一失败降级 503。 */
class ReadinessServiceTest {

    private static SelfMonitor monitor(AtomicLong clock) {
        SelfMonitor m = new SelfMonitor("0.1.0", "node-1", clock::get);
        m.setEvalIntervalSeconds(15);
        return m;
    }

    @Test
    void allChecksPassReturnsOk() throws Exception {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        mon.addEval();
        ReadinessService service = new ReadinessService(() -> {
        }, () -> {
        }, "victoriametrics", mon, clock::get);

        ReadinessService.Result result = service.check();

        assertTrue(result.ready());
        assertEquals("ok", result.body().get("status"));
        assertEquals(SystemController.VERSION, result.body().get("version"));
        assertEquals(0L, result.body().get("uptimeSeconds"));
        @SuppressWarnings("unchecked")
        Map<String, ReadinessService.Check> checks =
                (Map<String, ReadinessService.Check>) result.body().get("checks");
        assertTrue(checks.get("tsdb").ok);
        assertEquals("victoriametrics", checks.get("tsdb").detail);
        assertTrue(checks.get("database").ok);
        assertNull(checks.get("database").detail);
        assertTrue(checks.get("alertEngine").ok);

        String json = new ObjectMapper().writeValueAsString(result.body());
        assertFalse(json.contains("\"detail\":null"), "detail 为空时不应输出 null 字段");
    }

    @Test
    void tsdbFailureDegrades() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        mon.addEval();
        ReadinessService service = new ReadinessService(() -> {
            throw new RuntimeException("connection refused");
        }, () -> {
        }, "victoriametrics", mon, clock::get);

        ReadinessService.Result result = service.check();

        assertFalse(result.ready());
        assertEquals("degraded", result.body().get("status"));
        @SuppressWarnings("unchecked")
        Map<String, ReadinessService.Check> checks =
                (Map<String, ReadinessService.Check>) result.body().get("checks");
        assertFalse(checks.get("tsdb").ok);
        assertEquals("查询失败: connection refused", checks.get("tsdb").detail);
        assertTrue(checks.get("database").ok);
    }

    @Test
    void databaseFailureDegrades() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        mon.addEval();
        ReadinessService service = new ReadinessService(() -> {
        }, () -> {
            throw new RuntimeException("db down");
        }, "victoriametrics", mon, clock::get);

        ReadinessService.Result result = service.check();

        assertFalse(result.ready());
        @SuppressWarnings("unchecked")
        Map<String, ReadinessService.Check> checks =
                (Map<String, ReadinessService.Check>) result.body().get("checks");
        assertFalse(checks.get("database").ok);
        assertEquals("连接失败: db down", checks.get("database").detail);
    }

    @Test
    void stalledAlertEngineDegradesAfterGracePeriod() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        mon.addEval();
        clock.addAndGet(56_000L); // 15*3+5=50 秒宽限
        ReadinessService service = new ReadinessService(() -> {
        }, () -> {
        }, "victoriametrics", mon, clock::get);

        ReadinessService.Result result = service.check();

        assertFalse(result.ready());
        @SuppressWarnings("unchecked")
        Map<String, ReadinessService.Check> checks =
                (Map<String, ReadinessService.Check>) result.body().get("checks");
        assertFalse(checks.get("alertEngine").ok);
        assertEquals("评估已停摆 56 秒", checks.get("alertEngine").detail);
    }

    @Test
    void neverEvaluatedDegradesOnlyAfterGracePeriod() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        ReadinessService service = new ReadinessService(() -> {
        }, () -> {
        }, "victoriametrics", mon, clock::get);

        clock.addAndGet(50_000L);
        assertTrue(service.check().ready(), "宽限期内尚未完成首次评估不应判定停摆");

        clock.addAndGet(6_000L);
        ReadinessService.Result result = service.check();
        assertFalse(result.ready());
        @SuppressWarnings("unchecked")
        Map<String, ReadinessService.Check> checks =
                (Map<String, ReadinessService.Check>) result.body().get("checks");
        assertEquals("启动 56 秒仍未完成首次评估", checks.get("alertEngine").detail);
    }

    @Test
    void systemControllerReturns503WhenDegraded() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        SelfMonitor mon = monitor(clock);
        mon.addEval();
        ReadinessService service = new ReadinessService(() -> {
            throw new RuntimeException("tsdb down");
        }, () -> {
        }, "victoriametrics", mon, clock::get);
        SystemController controller = new SystemController(
                new LegacyConfig.AgentAuth(false, ""), null, null, service, null);

        ResponseEntity<Map<String, Object>> resp = controller.readyz();

        assertEquals(503, resp.getStatusCode().value());
        assertEquals("degraded", resp.getBody().get("status"));
    }
}
