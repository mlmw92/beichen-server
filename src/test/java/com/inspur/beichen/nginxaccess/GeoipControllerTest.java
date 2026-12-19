package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.auth.RequirePermission;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** IP 地理库管理接口：状态、上传、重置、测试查询与权限点。 */
class GeoipControllerTest {

    @TempDir
    Path tmp;

    private Path overridePath;
    private GeoDb db;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        overridePath = tmp.resolve("geoip/ip2region_v4.xdb");
        db = new GeoDb(overridePath.toString());
        mvc = MockMvcBuilders.standaloneSetup(new GeoipController(db)).build();
    }

    @Test
    void statusReturnsDbInfoEditableAndSamples() throws Exception {
        mvc.perform(get("/api/v1/system/geoip"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("builtin"))
                .andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.loaded").value(true))
                .andExpect(jsonPath("$.editable").value(true))
                .andExpect(jsonPath("$.samples.length()").value(3))
                .andExpect(jsonPath("$.samples[0].ip").value("114.114.114.114"))
                .andExpect(jsonPath("$.samples[0].country").value("中国"))
                .andExpect(jsonPath("$.samples[0].province").value("江苏"))
                .andExpect(jsonPath("$.samples[0].city").value("南京"))
                .andExpect(jsonPath("$.samples[0].region").isNotEmpty());
    }

    @Test
    void statusEditableFalseWhenNoOverridePath() throws Exception {
        GeoDb readonly = new GeoDb("");
        MockMvc readonlyMvc = MockMvcBuilders.standaloneSetup(new GeoipController(readonly)).build();
        readonlyMvc.perform(get("/api/v1/system/geoip"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.editable").value(false));
    }

    @Test
    void uploadValidXdbReplacesLibraryImmediately() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "ip2region_v4.xdb",
                "application/octet-stream", GeoDbTest.builtinBytes());
        mvc.perform(multipart("/api/v1/system/geoip/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("custom"))
                .andExpect(jsonPath("$.path").value(overridePath.toString()))
                .andExpect(jsonPath("$.editable").value(true))
                .andExpect(jsonPath("$.samples.length()").value(3));
        assertTrue(Files.exists(overridePath));
    }

    @Test
    void uploadRejectsMissingFileWrongExtensionAndInvalidContent() throws Exception {
        mvc.perform(multipart("/api/v1/system/geoip/upload"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("缺少上传文件（表单字段 file）"));

        MockMultipartFile txt = new MockMultipartFile("file", "db.txt",
                "text/plain", GeoDbTest.builtinBytes());
        mvc.perform(multipart("/api/v1/system/geoip/upload").file(txt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("仅支持 ip2region v4 的 .xdb 文件"));

        MockMultipartFile invalid = new MockMultipartFile("file", "bad.xdb",
                "application/octet-stream", new byte[2048]);
        mvc.perform(multipart("/api/v1/system/geoip/upload").file(invalid))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());

        MockMultipartFile tiny = new MockMultipartFile("file", "tiny.xdb",
                "application/octet-stream", new byte[100]);
        mvc.perform(multipart("/api/v1/system/geoip/upload").file(tiny))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());
        assertEquals("builtin", db.info().source(), "上传失败时保持原库不变");
    }

    @Test
    void uploadReturns503WhenOverridePathNotConfigured() throws Exception {
        MockMvc readonlyMvc = MockMvcBuilders.standaloneSetup(new GeoipController(new GeoDb(""))).build();
        MockMultipartFile file = new MockMultipartFile("file", "ip2region_v4.xdb",
                "application/octet-stream", GeoDbTest.builtinBytes());
        readonlyMvc.perform(multipart("/api/v1/system/geoip/upload").file(file))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("未配置 IP 地理库存放路径（application.yml: beichen.geoip-file）"));
    }

    @Test
    void resetDeletesOverrideAndReturnsBuiltin() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "ip2region_v4.xdb",
                "application/octet-stream", GeoDbTest.builtinBytes());
        mvc.perform(multipart("/api/v1/system/geoip/upload").file(file)).andExpect(status().isOk());
        assertTrue(Files.exists(overridePath));

        mvc.perform(post("/api/v1/system/geoip/reset"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("builtin"))
                .andExpect(jsonPath("$.samples.length()").value(3));
        assertFalse(Files.exists(overridePath));
    }

    @Test
    void testEndpointValidatesIpAndReturnsLocation() throws Exception {
        mvc.perform(get("/api/v1/system/geoip/test"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("缺少参数 ip"));

        mvc.perform(get("/api/v1/system/geoip/test").param("ip", "not-an-ip"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("查询失败：")));

        mvc.perform(get("/api/v1/system/geoip/test").param("ip", "223.5.5.5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ip").value("223.5.5.5"))
                .andExpect(jsonPath("$.country").value("中国"))
                .andExpect(jsonPath("$.province").value("浙江"))
                .andExpect(jsonPath("$.city").value("杭州"))
                .andExpect(jsonPath("$.region").isNotEmpty());
    }

    @Test
    void allEndpointsRequireSystemConfigPermission() {
        for (String name : new String[]{"status", "upload", "reset", "test"}) {
            Method m = null;
            for (Method candidate : GeoipController.class.getMethods()) {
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
