package com.inspur.beichen.asset;

import com.inspur.beichen.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 日志 → 资产联动反查测试：按人工声明的 logSource 与节点反查资产，
 * 按节点 + 命名空间 + Pod 名反查容器资产。
 */
class AssetLogMappingTest {

    private AssetStore store;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        store = new AssetStore(jdbc);
    }

    @Test
    void assetsByLogSourceMatchesManualValueAndNode() {
        store.createManual(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("logSource", "applog"), "tester", "req-1");
        store.createManual(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("logSource", "applog"), "tester", "req-2");
        store.createManual(AssetStore.TYPE_HOST, "db-01", "db-01", "db-01",
                Map.of("logSource", "dblog"), "tester", "req-3");
        // 采集值里的 logSource 不算数
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-03", "web-03", "web-03",
                Map.of("logSource", "applog"));

        List<Asset> got = store.assetsByLogSource("applog", "web-01");
        assertEquals(1, got.size());
        assertEquals("web-01", got.get(0).naturalKey);

        assertEquals(2, store.assetsByLogSource("applog", "").size(),
                "不指定节点返回全部同名来源候选");
        assertTrue(store.assetsByLogSource("applog", "db-01").isEmpty(),
                "节点不匹配不能命中");
        assertTrue(store.assetsByLogSource("no-such", "web-01").isEmpty());
        assertTrue(store.assetsByLogSource("", "web-01").isEmpty());
    }

    @Test
    void assetsByPodMatchesTypeNamespaceNameAndNode() {
        store.upsertDiscovered(AssetStore.TYPE_POD, "k8s/c1/yingzhao-demo/web-1", "web-1", "worker-01",
                Map.of("namespace", "yingzhao-demo"));
        store.upsertDiscovered(AssetStore.TYPE_POD, "k8s/c2/yingzhao-demo/web-1", "web-1", "worker-02",
                Map.of("namespace", "yingzhao-demo"));
        store.upsertDiscovered(AssetStore.TYPE_POD, "k8s/c1/kube-system/coredns", "coredns", "worker-01",
                Map.of("namespace", "kube-system"));
        // 同名主机不能被当成 Pod
        store.upsertDiscovered(AssetStore.TYPE_HOST, "web-1", "web-1", "worker-01",
                Map.of("namespace", "yingzhao-demo"));

        List<Asset> got = store.assetsByPod("worker-01", "yingzhao-demo", "web-1");
        assertEquals(1, got.size());
        assertEquals("worker-01", got.get(0).node);
        assertEquals("web-1", got.get(0).name);

        assertEquals(2, store.assetsByPod("", "yingzhao-demo", "web-1").size(),
                "不指定节点返回全部同名候选");
        assertTrue(store.assetsByPod("worker-03", "yingzhao-demo", "web-1").isEmpty());
        assertTrue(store.assetsByPod("worker-01", "default", "web-1").isEmpty());
        assertTrue(store.assetsByPod("worker-01", "yingzhao-demo", "web-9").isEmpty());
        assertTrue(store.assetsByPod("worker-01", "", "web-1").isEmpty());
        assertTrue(store.assetsByPod("worker-01", "yingzhao-demo", "").isEmpty());
    }
}
