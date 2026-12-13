package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.Point;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class K8sInstancesControllerTest {

    private VmQueryClient vm;
    private NodeRegistry nodes;
    private K8sInstancesController controller;

    @BeforeEach
    void setUp() {
        vm = mock(VmQueryClient.class);
        when(vm.queryInstant(any(), any(), any())).thenReturn(List.of());
        when(vm.queryRange(any(), any(), any(), anyLong(), anyLong(), anyLong())).thenReturn(List.of());
        nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                return List.of();
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        register("h1", "g1");
        register("h2", "g2");
        controller = new K8sInstancesController(vm, nodes);
    }

    @Test
    void aggregatesClustersSortedByName() {
        when(vm.queryInstant(null, "k8s_cluster_up", Map.of())).thenReturn(List.of(
                series(Map.of("node", "h1", "instance", "prod", "name", "prod-cluster", "version", "1.29", "group", "g1"), 1),
                series(Map.of("node", "h1", "instance", "dev", "name", "dev-cluster", "version", "1.28", "group", "g1"), 0)));
        when(vm.queryInstant(null, "k8s_pods_pending", Map.of()))
                .thenReturn(List.of(series(Map.of("node", "h1", "instance", "prod"), 2)));

        Map<String, Object> body = controller.instances(null);

        @SuppressWarnings("unchecked")
        List<K8sInstancesController.Cluster> clusters = (List<K8sInstancesController.Cluster>) body.get("clusters");
        assertEquals(2, clusters.size());
        assertEquals("dev-cluster", clusters.get(0).name());
        assertFalse(clusters.get(0).up());
        assertEquals("prod-cluster", clusters.get(1).name());
        assertTrue(clusters.get(1).up());
        assertEquals(2, clusters.get(1).podsPending());
        assertEquals(2, clusters.get(1).podsAbnormal(), "没有 abnormal 指标时退回 pending+failed");
    }

    @Test
    void configuredInstanceWithoutMetricsIsListedOffline() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "g1";
        ReportPayload.K8sInstance ki = new ReportPayload.K8sInstance();
        ki.instance = "staging";
        ki.name = "staging-cluster";
        ki.node = "h1";
        ki.group = "g1";
        p.k8sInstances = List.of(ki);
        nodes.register(p);

        @SuppressWarnings("unchecked")
        List<K8sInstancesController.Cluster> clusters =
                (List<K8sInstancesController.Cluster>) controller.instances(null).get("clusters");

        assertEquals(1, clusters.size());
        assertEquals("staging-cluster", clusters.get(0).name());
        assertFalse(clusters.get(0).up());
    }

    @Test
    void buildsNodeDetails() {
        when(vm.queryInstant(null, "k8s_node_ready", Map.of())).thenReturn(List.of(
                series(Map.of("instance", "prod", "node_name", "worker-1", "role", "worker",
                        "internal_ip", "10.0.0.2", "name", "prod-cluster"), 1)));
        when(vm.queryInstant(null, "k8s_node_cpu_usage_cores", Map.of())).thenReturn(List.of(
                series(Map.of("instance", "prod", "node_name", "worker-1"), 1.234)));

        @SuppressWarnings("unchecked")
        List<K8sInstancesController.NodeInfo> nodes =
                (List<K8sInstancesController.NodeInfo>) controller.instances(null).get("nodes");

        assertEquals(1, nodes.size());
        assertEquals("worker-1", nodes.get(0).nodeName());
        assertTrue(nodes.get(0).ready());
        assertEquals(1.23, nodes.get(0).cpuCores());
    }

    @Test
    void podsUseLatestNonZeroPhaseInWindow() {
        when(vm.queryRange(isNull(), eq("k8s_pod_phase"), any(), anyLong(), anyLong(), anyLong())).thenReturn(List.of(
                new Series(Map.of("node", "h1", "instance", "prod", "namespace", "default", "pod", "web-1",
                                "phase", "Running", "status", "CrashLoopBackOff", "name", "prod-cluster"),
                        List.of(new Point(1000, 1), new Point(2000, 2))),
                new Series(Map.of("node", "h1", "instance", "prod", "namespace", "default", "pod", "web-2",
                                "phase", "Running", "name", "prod-cluster"),
                        List.of(new Point(1000, 0)))));

        @SuppressWarnings("unchecked")
        List<K8sInstancesController.PodInfo> pods =
                (List<K8sInstancesController.PodInfo>) controller.instances(null).get("pods");

        assertEquals(1, pods.size());
        assertEquals("web-1", pods.get(0).pod());
        assertEquals("CrashLoopBackOff", pods.get(0).status());
        assertEquals("Running", pods.get(0).phase());
    }

    @Test
    void restrictedUserOnlySeesVisibleClusters() {
        when(vm.queryInstant(null, "k8s_cluster_up", Map.of())).thenReturn(List.of(
                series(Map.of("node", "h1", "instance", "prod", "name", "prod-cluster"), 1),
                series(Map.of("node", "h2", "instance", "other", "name", "other-cluster"), 1)));
        when(vm.queryInstant(null, "k8s_node_ready", Map.of())).thenReturn(List.of(
                series(Map.of("instance", "prod", "node_name", "worker-1"), 1),
                series(Map.of("instance", "other", "node_name", "worker-9"), 1)));
        AuthPrincipal p = new AuthPrincipal("alice", "Alice", List.of(), List.of(),
                Scope.restricted(List.of("g1")), 0);

        Map<String, Object> body = controller.instances(p);

        @SuppressWarnings("unchecked")
        List<K8sInstancesController.Cluster> clusters = (List<K8sInstancesController.Cluster>) body.get("clusters");
        assertEquals(List.of("prod-cluster"), clusters.stream().map(K8sInstancesController.Cluster::name).toList());
        @SuppressWarnings("unchecked")
        List<K8sInstancesController.NodeInfo> nodeList = (List<K8sInstancesController.NodeInfo>) body.get("nodes");
        assertEquals(List.of("worker-1"), nodeList.stream().map(K8sInstancesController.NodeInfo::nodeName).toList());
    }

    private static Series series(Map<String, String> labels, double value) {
        return new Series(labels, List.of(new Point(1000, value)));
    }

    private void register(String name, String group) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = group;
        nodes.register(p);
    }
}
