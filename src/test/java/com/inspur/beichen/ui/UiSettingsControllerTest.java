package com.inspur.beichen.ui;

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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** UI 品牌与模块开关接口：匿名读取、部分更新、校验错误与权限点。 */
class UiSettingsControllerTest {

    private UiSettingsStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new UiSettingsStore(documents);
        mvc = MockMvcBuilders.standaloneSetup(new UiSettingsController(store))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void getReturnsDefaultBrandWithoutDisabledField() throws Exception {
        mvc.perform(get("/api/v1/ui/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("北辰"))
                .andExpect(jsonPath("$.logo").value(""))
                .andExpect(jsonPath("$.footer").value(""))
                .andExpect(jsonPath("$.subtitle").value("运维平台"))
                .andExpect(jsonPath("$.disabled").doesNotExist());
    }

    @Test
    void putIsPartialUpdateAndKeepsBrandFields() throws Exception {
        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"北辰运维\",\"logo\":\"https://example.com/logo.png\","
                                + "\"footer\":\"<b>页脚</b>\",\"subtitle\":\"运维中心\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.config.name").value("北辰运维"))
                .andExpect(jsonPath("$.config.subtitle").value("运维中心"));

        // 只保存模块开关：品牌字段不能被清空
        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":[\"logs\",\"notify\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.name").value("北辰运维"))
                .andExpect(jsonPath("$.config.logo").value("https://example.com/logo.png"))
                .andExpect(jsonPath("$.config.footer").value("<b>页脚</b>"))
                .andExpect(jsonPath("$.config.subtitle").value("运维中心"))
                .andExpect(jsonPath("$.config.disabled[0]").value("logs"))
                .andExpect(jsonPath("$.config.disabled[1]").value("notify"));

        // 只改副标题：开关与品牌其余字段保留
        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subtitle\":\"新副标题\",\"name\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.name").value("北辰运维"))
                .andExpect(jsonPath("$.config.subtitle").value("新副标题"))
                .andExpect(jsonPath("$.config.disabled.length()").value(2));

        mvc.perform(get("/api/v1/ui/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("北辰运维"))
                .andExpect(jsonPath("$.disabled[0]").value("logs"));
    }

    @Test
    void putRejectsInvalidPayload() throws Exception {
        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":[\"alerts\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("模块 \"alerts\" 不允许关闭"));

        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + "x".repeat(65) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("系统名称过长（上限 64 字符）"));

        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":\"logs\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请求格式错误"));

        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":123}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请求格式错误"));

        mvc.perform(put("/api/v1/ui/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void putRequiresSystemConfigPermission() throws Exception {
        Method put = UiSettingsController.class.getMethod("save", com.fasterxml.jackson.databind.JsonNode.class);
        RequirePermission rp = put.getAnnotation(RequirePermission.class);
        assertNotNull(rp, "PUT 需要 @RequirePermission");
        assertEquals("system:config", rp.value());
        assertNull(UiSettingsController.class.getMethod("get").getAnnotation(RequirePermission.class),
                "GET 允许匿名访问，不要求权限注解");
        assertEquals(List.of("logs"), store.save(configWithDisabled("logs")).disabled);
    }

    private static UiConfig configWithDisabled(String... keys) {
        UiConfig c = new UiConfig();
        c.name = "北辰";
        c.disabled = List.of(keys);
        return c;
    }
}
