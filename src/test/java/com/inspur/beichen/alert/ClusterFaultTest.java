package com.inspur.beichen.alert;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 集群故障判定：逐条对照 Go 版 ClassifyClusterFault 的判定顺序与文案。 */
class ClusterFaultTest {

    private ClusterFault.Member member(String instance, String role, boolean up) {
        return new ClusterFault.Member("n1", instance, "", role, "cluster", up, 1, null, null, null);
    }

    @Test
    void noPrimaryFires() {
        String fault = ClusterFault.classify(List.of(
                member("a", "SECONDARY", true),
                member("b", "SECONDARY", true)));
        assertTrue(fault.contains("无主"));
    }

    @Test
    void multiPrimaryInSingleModeFires() {
        String fault = ClusterFault.classify(List.of(
                member("a", "PRIMARY", true),
                member("b", "PRIMARY", true)));
        assertTrue(fault.contains("多主"));
        assertTrue(fault.contains("疑似脑裂"));
    }

    @Test
    void multiPrimaryModeIsHealthy() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, false, null, null);
        ClusterFault.Member b = new ClusterFault.Member("n1", "b", "", "PRIMARY", "cluster",
                true, 1, false, null, null);
        assertEquals("", ClusterFault.classify(List.of(a, b)));
    }

    @Test
    void partialPrimaryInMultiModeFires() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, false, null, null);
        ClusterFault.Member b = new ClusterFault.Member("n1", "b", "", "SECONDARY", "cluster",
                true, 1, false, null, null);
        assertTrue(ClusterFault.classify(List.of(a, b)).contains("多主模式下的角色不一致"));
    }

    @Test
    void modeMismatchFires() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, true, null, null);
        ClusterFault.Member b = new ClusterFault.Member("n1", "b", "", "SECONDARY", "cluster",
                true, 1, false, null, null);
        assertTrue(ClusterFault.classify(List.of(a, b)).contains("模式配置不一致"));
    }

    @Test
    void viewSplitFires() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, true, List.of("a", "b"), null);
        ClusterFault.Member b = new ClusterFault.Member("n1", "b", "", "SECONDARY", "cluster",
                true, 1, true, List.of("a"), null);
        String fault = ClusterFault.classify(List.of(a, b));
        assertTrue(fault.contains("组视图分裂"));
        assertTrue(fault.contains("a 看到 2 个成员"));
    }

    @Test
    void unreadyMemberFires() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, true, List.of("a", "b"), Map.of("a", "ONLINE", "b", "RECOVERING"));
        ClusterFault.Member b = new ClusterFault.Member("n1", "b", "", "SECONDARY", "cluster",
                true, 1, true, List.of("a", "b"), Map.of("a", "ONLINE", "b", "RECOVERING"));
        assertTrue(ClusterFault.classify(List.of(a, b)).contains("未就绪"));
    }

    @Test
    void missingFromGroupFires() {
        ClusterFault.Member inGroup = new ClusterFault.Member("n1", "a", "", "PRIMARY", "cluster",
                true, 1, true, List.of("a", "b"), null);
        ClusterFault.Member outGroup = member("b", "SECONDARY", true);
        assertTrue(ClusterFault.classify(List.of(inGroup, outGroup)).contains("未在组复制中"));
    }

    @Test
    void typeWithoutRoleInfoIsHealthy() {
        ClusterFault.Member a = new ClusterFault.Member("n1", "c1", "", "", "cluster",
                true, 1, null, null, null);
        ClusterFault.Member b = new ClusterFault.Member("n1", "c2", "", "", "cluster",
                true, 1, null, null, null);
        assertEquals("", ClusterFault.classify(List.of(a, b)));
    }

    @Test
    void allDownIsHealthy() {
        assertEquals("", ClusterFault.classify(List.of(
                member("a", "SECONDARY", false),
                member("b", "SECONDARY", false))));
    }
}
