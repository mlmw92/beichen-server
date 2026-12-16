package com.inspur.beichen.screen;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 数据大屏配置存储：默认值、旧配置补全回退、明文 YAML 持久化与 Go 互读。 */
class ScreenConfigStoreTest {

    private ConfigDocumentStore documents;
    private ScreenConfigStore store;

    @BeforeEach
    void setUp() {
        documents = new ConfigDocumentStore(TestDb.newJdbc());
        store = new ScreenConfigStore(documents);
    }

    @Test
    void defaultsAndInitializesPlainYamlDocument() {
        ScreenConfig cfg = store.get();
        assertEquals(30, cfg.refreshInterval);
        assertEquals("", cfg.deployLocation);
        assertEquals(5, cfg.modules.size());
        for (String key : java.util.List.of("kpiTop", "hostMonitor", "middlewareMonitor", "nginxAnalysis", "alerts")) {
            assertEquals(Boolean.TRUE, cfg.modules.get(key), key + " 默认开启");
        }
        ConfigDocumentStore.Document doc = documents.load(ScreenConfigStore.NAMESPACE);
        assertNotNull(doc, "首次加载写入默认配置");
        assertTrue(doc.payload().contains("\"encoding\":\"base64\""), "与 Go 版一致使用明文 YAML");
    }

    @Test
    void loadsGoConfigFillingMissingModulesAndFallingBackInvalidValues() {
        String yaml = "modules:\n  alerts: false\n  custom: true\nrefreshInterval: 15\ndeployLocation: 火星\n";
        new ConfigDocumentPersister(documents, ScreenConfigStore.NAMESPACE, null, "yaml")
                .save(yaml.getBytes(StandardCharsets.UTF_8), "go");

        ScreenConfig cfg = new ScreenConfigStore(documents).get();
        assertEquals(Boolean.FALSE, cfg.modules.get("alerts"), "已有开关保留");
        assertEquals(Boolean.TRUE, cfg.modules.get("custom"), "未知模块键保留");
        assertEquals(Boolean.TRUE, cfg.modules.get("kpiTop"), "缺失模块补默认开启");
        assertEquals(Boolean.TRUE, cfg.modules.get("hostMonitor"));
        assertEquals(30, cfg.refreshInterval, "非法刷新间隔回退默认 30");
        assertEquals("", cfg.deployLocation, "非法部署地回退为空（自动探测）");
    }

    @Test
    void retainsValidDeployLocationAndRefreshInterval() {
        String yaml = "modules:\n  alerts: true\nrefreshInterval: 60\ndeployLocation: 广东\n";
        new ConfigDocumentPersister(documents, ScreenConfigStore.NAMESPACE, null, "yaml")
                .save(yaml.getBytes(StandardCharsets.UTF_8), "go");

        ScreenConfig cfg = new ScreenConfigStore(documents).get();
        assertEquals(60, cfg.refreshInterval);
        assertEquals("广东", cfg.deployLocation);
    }

    @Test
    void savesAndReloads() {
        ScreenConfig next = new ScreenConfig();
        next.modules = Map.of("alerts", false);
        next.refreshInterval = 10;
        next.deployLocation = "北京";
        store.save(next);

        ScreenConfig reloaded = new ScreenConfigStore(documents).get();
        assertEquals(Boolean.FALSE, reloaded.modules.get("alerts"), "已保存的关闭项保留");
        assertEquals(Boolean.TRUE, reloaded.modules.get("kpiTop"), "重新加载时缺失模块补默认开启");
        assertEquals(10, reloaded.refreshInterval);
        assertEquals("北京", reloaded.deployLocation);
    }

    @Test
    void validatesRefreshIntervalsAndProvinces() {
        for (int v : new int[]{10, 20, 30, 60}) {
            assertTrue(ScreenConfigStore.isValidRefreshInterval(v));
        }
        assertFalse(ScreenConfigStore.isValidRefreshInterval(15));
        assertFalse(ScreenConfigStore.isValidRefreshInterval(0));
        for (String p : new String[]{"北京", "广东", "内蒙古", "广西", "西藏", "宁夏", "新疆", "台湾", "香港", "澳门"}) {
            assertTrue(ScreenConfigStore.isValidDeployLocation(p), p);
        }
        assertFalse(ScreenConfigStore.isValidDeployLocation("火星"));
        assertFalse(ScreenConfigStore.isValidDeployLocation(""));
    }
}
