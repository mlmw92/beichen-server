package com.inspur.beichen.screen;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 数据大屏配置接口：默认值、保存、校验错误与权限点。 */
class ScreenConfigControllerTest {

    private ScreenConfigStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new ScreenConfigStore(documents);
        mvc = MockMvcBuilders.standaloneSetup(new ScreenConfigController(store))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void getReturnsDefaultConfig() throws Exception {
        mvc.perform(get("/api/v1/screen/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.modules.kpiTop").value(true))
                .andExpect(jsonPath("$.modules.hostMonitor").value(true))
                .andExpect(jsonPath("$.modules.middlewareMonitor").value(true))
                .andExpect(jsonPath("$.modules.nginxAnalysis").value(true))
                .andExpect(jsonPath("$.modules.alerts").value(true))
                .andExpect(jsonPath("$.refreshInterval").value(30))
                .andExpect(jsonPath("$.deployLocation").value(""));
    }

    @Test
    void putSavesAndGetReturnsUpdatedConfig() throws Exception {
        String body = """
                {"modules":{"kpiTop":true,"hostMonitor":false,"middlewareMonitor":true,
                 "nginxAnalysis":true,"alerts":true},"refreshInterval":10,"deployLocation":"北京"}
                """;
        mvc.perform(put("/api/v1/screen/config")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("已保存"));

        mvc.perform(get("/api/v1/screen/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.modules.hostMonitor").value(false))
                .andExpect(jsonPath("$.refreshInterval").value(10))
                .andExpect(jsonPath("$.deployLocation").value("北京"));
    }

    @Test
    void zeroRefreshIntervalFallsBackToDefault() throws Exception {
        mvc.perform(put("/api/v1/screen/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"modules\":{\"alerts\":true},\"refreshInterval\":0,\"deployLocation\":\"\"}"))
                .andExpect(status().isOk());
        assertEquals(30, store.get().refreshInterval, "未传刷新间隔沿用默认 30 秒");
    }

    @Test
    void rejectsInvalidRefreshIntervalOrDeployLocation() throws Exception {
        mvc.perform(put("/api/v1/screen/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"modules\":{},\"refreshInterval\":15,\"deployLocation\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("刷新间隔仅支持 10/20/30/60 秒"));

        mvc.perform(put("/api/v1/screen/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"modules\":{},\"refreshInterval\":30,\"deployLocation\":\"火星\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("服务器所在地需为省级行政区名称"));

        mvc.perform(put("/api/v1/screen/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void bothMethodsRequireSystemConfigPermission() throws Exception {
        for (String name : new String[]{"get", "save"}) {
            Method m = null;
            for (Method candidate : ScreenConfigController.class.getMethods()) {
                if (candidate.getName().equals(name)) {
                    m = candidate;
                    break;
                }
            }
            assertNotNull(m, "找不到方法 " + name);
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, name + " 缺少 @RequirePermission");
            assertEquals("system:config", rp.value());
        }
    }
}
