package com.inspur.beichen.node;

import com.inspur.beichen.ingest.ReportPayload;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NodeRegistryTest {

    private final InMemoryStore store = new InMemoryStore();
    private final NodeRegistry registry = new NodeRegistry(store);

    @Test
    void newAgentGroupFallsBackToDefault() {
        ReportPayload p = payload("h1", "");
        registry.register(p);
        assertEquals("default", registry.get("h1").orElseThrow().group);
    }

    @Test
    void existingServerGroupIsNotOverwrittenByAgent() {
        ReportPayload first = payload("h1", "prod");
        registry.register(first);
        registry.setGroup("h1", "server-group");
        registry.register(payload("h1", "agent-default"));
        assertEquals("server-group", registry.get("h1").orElseThrow().group);
    }

    @Test
    void newNodeWithoutModeDefaultsToEmptyString() {
        ReportPayload p = payload("h1", "default");
        p.mode = null;
        registry.register(p);
        assertEquals("", registry.get("h1").orElseThrow().mode);
    }

    @Test
    void existingModeIsKeptWhenPayloadModeEmptyOrInvalid() {
        ReportPayload first = payload("h1", "default");
        first.mode = "collect";
        registry.register(first);
        ReportPayload second = payload("h1", "default");
        second.mode = "unknown";
        registry.register(second);
        assertEquals("collect", registry.get("h1").orElseThrow().mode);
    }

    @Test
    void edgeAndHubAreNotListedAsHostNodes() {
        registry.register(payload("collect-1", "default"));
        ReportPayload edge = payload("edge-1", "default");
        edge.mode = "edge";
        registry.register(edge);
        List<String> names = registry.listHostNodes().stream().map(n -> n.hostname).toList();
        assertEquals(List.of("collect-1"), names);
    }

    @Test
    void heartbeatFlushWritesLastSeen() {
        registry.register(payload("h1", "default"));
        registry.flushHeartbeats();
        assertEquals(1, store.heartbeats.size());
        assertEquals("h1", store.heartbeats.get(0).hostname());
        assertEquals("online", store.heartbeats.get(0).status());
    }

    @Test
    void unchangedHostInfoDoesNotTriggerUpsert() {
        ReportPayload first = payload("h1", "default");
        first.hostInfo = hostInfo();
        registry.register(first);
        int afterFirst = store.upserts;

        ReportPayload second = payload("h1", "default");
        second.hostInfo = hostInfo();
        registry.register(second);

        assertEquals(afterFirst, store.upserts);
    }

    private static com.inspur.beichen.ingest.HostInfo hostInfo() {
        com.inspur.beichen.ingest.HostInfo h = new com.inspur.beichen.ingest.HostInfo();
        h.cpuModel = "x86";
        h.cpuCores = 8;
        h.memoryTotal = java.math.BigInteger.valueOf(1024);
        h.diskTotal = java.math.BigInteger.valueOf(2048);
        h.diskUsed = java.math.BigInteger.valueOf(512);
        h.bootTime = 100;
        return h;
    }

    private static ReportPayload payload(String node, String group) {
        ReportPayload p = new ReportPayload();
        p.node = node;
        p.group = group;
        p.ip = "10.0.0.1";
        p.os = "linux";
        p.arch = "amd64";
        p.mode = "collect";
        p.metrics = List.of();
        return p;
    }

    static class InMemoryStore implements NodeStore {
        final List<Node> saved = new ArrayList<>();
        final List<NodeStore.Heartbeat> heartbeats = new ArrayList<>();
        int upserts;

        @Override
        public List<Node> loadAll() {
            return saved;
        }

        @Override
        public void upsert(Node node) {
            upserts++;
            saved.removeIf(n -> n.hostname.equals(node.hostname));
            saved.add(node);
        }

        @Override
        public void flushHeartbeats(List<NodeStore.Heartbeat> states) {
            heartbeats.addAll(states);
        }
    }
}
