package com.inspur.beichen.dashboard;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 自定义仪表盘接口：CRUD、校验、错误码与权限点。 */
class DashboardControllerTest {

    private DashboardStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new DashboardStore(new ConfigDocumentPersister(
                documents, DashboardStore.NAMESPACE, null, "yaml"), () -> 1_700_000_000_000L);
        mvc = MockMvcBuilders.standaloneSetup(new DashboardController(store))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void listsAndGetsDashboards() throws Exception {
        mvc.perform(get("/api/v1/dashboards"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dashboards.length()").value(0));

        Dashboard created = store.create("看板A", List.of());
        mvc.perform(get("/api/v1/dashboards"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dashboards[0].id").value(created.id))
                .andExpect(jsonPath("$.dashboards[0].name").value("看板A"))
                .andExpect(jsonPath("$.dashboards[0].updated").value(1_700_000_000_000L))
                .andExpect(jsonPath("$.dashboards[0].panels.length()").value(0));

        mvc.perform(get("/api/v1/dashboards/" + created.id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(created.id))
                .andExpect(jsonPath("$.name").value("看板A"));

        mvc.perform(get("/api/v1/dashboards/db-missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("看板不存在"));
    }

    @Test
    void createsUpdatesAndDeletesDashboard() throws Exception {
        String body = """
                {"name":"生产看板","panels":[
                  {"title":"CPU","chartType":"line","metric":"cpu_usage","node":"web-01",
                   "labels":{"job":"app"},"range":"1h","step":60000,"size":"half","_id":"pnl-1"}
                ]}
                """;
        String response = mvc.perform(post("/api/v1/dashboards")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("生产看板"))
                .andExpect(jsonPath("$.panels[0].metric").value("cpu_usage"))
                .andExpect(jsonPath("$.panels[0].labels.job").value("app"))
                .andReturn().getResponse().getContentAsString();
        String id = store.list().get(0).id;
        assertTrue(response.contains(id));

        // 前端携带的临时 _id 不落库也不报错
        mvc.perform(get("/api/v1/dashboards/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.panels[0].title").value("CPU"));

        mvc.perform(put("/api/v1/dashboards/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改名\",\"panels\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        assertEquals("改名", store.get(id).orElseThrow().name);
        assertTrue(store.get(id).orElseThrow().panels.isEmpty());

        mvc.perform(delete("/api/v1/dashboards/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        assertTrue(store.get(id).isEmpty());
    }

    @Test
    void rejectsInvalidRequests() throws Exception {
        mvc.perform(post("/api/v1/dashboards")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("看板名称不能为空"));

        mvc.perform(post("/api/v1/dashboards")
                        .contentType(MediaType.APPLICATION_JSON).content("{bad json"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/v1/dashboards/db-missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"panels\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("看板不存在: db-missing"));

        mvc.perform(delete("/api/v1/dashboards/db-missing"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("看板不存在: db-missing"));
    }

    @Test
    void enforcesPermissionPoints() throws Exception {
        assertPermission("list", "dashboard:read");
        assertPermission("get", "dashboard:read");
        assertPermission("create", "dashboard:write");
        assertPermission("update", "dashboard:write");
        assertPermission("delete", "dashboard:write");
    }

    private void assertPermission(String methodName, String expected) throws Exception {
        for (Method m : DashboardController.class.getMethods()) {
            if (!m.getName().equals(methodName)) {
                continue;
            }
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertNotNull(rp, methodName + " 缺少 @RequirePermission");
            assertEquals(expected, rp.value());
            return;
        }
        fail("找不到方法 " + methodName);
    }
}
