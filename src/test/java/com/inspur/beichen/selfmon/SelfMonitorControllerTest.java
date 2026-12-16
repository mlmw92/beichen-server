package com.inspur.beichen.selfmon;

import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 自监控状态接口：返回快照与指标前缀，要求 dashboard:read 权限。 */
class SelfMonitorControllerTest {

    @Test
    void statusReturnsSnapshotFields() throws Exception {
        SelfMonitor monitor = new SelfMonitor("1.2.3", "node-1", () -> 1_700_000_000_000L);
        monitor.addHttpRequest(200);
        monitor.addHttpRequest(500);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SelfMonitorController(monitor))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(get("/api/v1/self/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metricPrefix").value("self_"))
                .andExpect(jsonPath("$.nodeLabel").value("node-1"))
                .andExpect(jsonPath("$.collectedAt").value(1_700_000_000_000L))
                .andExpect(jsonPath("$.metrics.version").value("1.2.3"))
                .andExpect(jsonPath("$.metrics.node").value("node-1"))
                .andExpect(jsonPath("$.metrics.http.requests").value(2))
                .andExpect(jsonPath("$.metrics.http.errors").value(1))
                .andExpect(jsonPath("$.metrics.tsdb.writeTotal").value(0))
                .andExpect(jsonPath("$.metrics.alert.evalAgeSeconds").value(-1));
    }

    @Test
    void statusRequiresDashboardReadPermission() throws Exception {
        Method status = SelfMonitorController.class.getMethod("status");
        RequirePermission rp = status.getAnnotation(RequirePermission.class);
        assertNotNull(rp, "自监控状态接口需要 @RequirePermission");
        assertEquals("dashboard:read", rp.value());
    }
}
