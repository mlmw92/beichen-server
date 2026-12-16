package com.inspur.beichen.retention;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.report.ReportGenerator;
import com.inspur.beichen.security.SecurityStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 数据保留策略接口：查询现状、保存策略、立即清理与权限点。 */
class RetentionControllerTest {

    private JdbcTemplate jdbc;
    private ConfigDocumentStore docs;
    private RetentionManager manager;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        docs = new ConfigDocumentStore(jdbc);
        manager = new RetentionManager(docs, new AckStore(jdbc),
                new ReportGenerator(null, null, null, java.nio.file.Path.of("target/test-reports")),
                new AuditStore(jdbc, null, ""), new SecurityStore(docs),
                "", "victorialogs", System::currentTimeMillis);
        mvc = MockMvcBuilders.standaloneSetup(new RetentionController(manager))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void getReturnsDefaultsAndStatusShape() throws Exception {
        mvc.perform(get("/api/v1/system/retention"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.enabled").value(true))
                .andExpect(jsonPath("$.config.acksDays").value(90))
                .andExpect(jsonPath("$.config.reportsDays").value(180))
                .andExpect(jsonPath("$.config.auditDays").value(180))
                .andExpect(jsonPath("$.config.logsDays").value(7))
                .andExpect(jsonPath("$.config.intervalHours").value(24))
                .andExpect(jsonPath("$.acks.total").value(0))
                .andExpect(jsonPath("$.acks.handled").value(0))
                .andExpect(jsonPath("$.reports.files").value(0))
                .andExpect(jsonPath("$.reports.bytes").value(0))
                .andExpect(jsonPath("$.logs.files").value(0))
                .andExpect(jsonPath("$.audit.count").value(0))
                .andExpect(jsonPath("$.audit.cap").value(AuditStore.MAX_ROWS))
                .andExpect(jsonPath("$.security.count").value(0))
                .andExpect(jsonPath("$.security.cap").value(SecurityStore.MAX_EVENTS))
                .andExpect(jsonPath("$.tsdb.addr").value(""))
                .andExpect(jsonPath("$.tsdb.error").value("未配置时序库地址"))
                .andExpect(jsonPath("$.logsBackend").value("victorialogs"))
                .andExpect(jsonPath("$.lastCleanup").doesNotExist());
    }

    @Test
    void putSavesConfigNormalizedAndReloads() throws Exception {
        mvc.perform(put("/api/v1/system/retention")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"acksDays\":30,\"reportsDays\":-5,"
                                + "\"auditDays\":0,\"logsDays\":7,\"intervalHours\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.enabled").value(false))
                .andExpect(jsonPath("$.config.acksDays").value(30))
                .andExpect(jsonPath("$.config.reportsDays").value(0))
                .andExpect(jsonPath("$.config.auditDays").value(0))
                .andExpect(jsonPath("$.config.logsDays").value(7))
                .andExpect(jsonPath("$.config.intervalHours").value(24));

        mvc.perform(get("/api/v1/system/retention"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.enabled").value(false))
                .andExpect(jsonPath("$.config.acksDays").value(30));
    }

    @Test
    void putRejectsMalformedBody() throws Exception {
        mvc.perform(put("/api/v1/system/retention")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("请求体解析失败: ")));

        mvc.perform(put("/api/v1/system/retention")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("请求体解析失败: ")));
    }

    @Test
    void putSaveFailureReturns500WithPrefix() throws Exception {
        RetentionManager failing = new RetentionManager(docs, null, null, null, null,
                "", "", System::currentTimeMillis) {
            @Override
            public void save(RetentionConfig cfg) {
                throw new IllegalStateException("磁盘满");
            }
        };
        MockMvc failingMvc = MockMvcBuilders.standaloneSetup(new RetentionController(failing))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        failingMvc.perform(put("/api/v1/system/retention")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"acksDays\":90,\"reportsDays\":180,"
                                + "\"auditDays\":180,\"logsDays\":7,\"intervalHours\":24}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("保存失败: 磁盘满"));
    }

    @Test
    void cleanupReturnsResultAndShowsLastCleanupInStatus() throws Exception {
        mvc.perform(post("/api/v1/system/retention/cleanup"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.at").isNumber())
                .andExpect(jsonPath("$.acksRemoved").value(0))
                .andExpect(jsonPath("$.auditRemoved").value(0))
                .andExpect(jsonPath("$.reportFilesRemoved").value(0))
                .andExpect(jsonPath("$.reportHistoryRemoved").value(0))
                .andExpect(jsonPath("$.freedBytes").value(0))
                .andExpect(jsonPath("$.skipped").doesNotExist())
                .andExpect(jsonPath("$.errors").doesNotExist());

        mvc.perform(get("/api/v1/system/retention"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastCleanup.at").isNumber())
                .andExpect(jsonPath("$.lastCleanup.acksRemoved").value(0));
    }

    @Test
    void allEndpointsRequireSystemConfigPermission() throws Exception {
        for (Method method : new Method[]{
                RetentionController.class.getMethod("get"),
                RetentionController.class.getMethod("save", String.class),
                RetentionController.class.getMethod("cleanup")}) {
            RequirePermission rp = method.getAnnotation(RequirePermission.class);
            assertNotNull(rp, method.getName() + " 需要 @RequirePermission");
            assertEquals("system:config", rp.value(), method.getName());
        }
    }
}
