package com.inspur.beichen.runtime;

import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HeartbeatSchedulerTest {

    @Test
    void shutdownFlushesPendingHeartbeats() {
        Store store = new Store();
        NodeRegistry registry = new NodeRegistry(store);
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        p.mode = "collect";
        p.metrics = List.of();
        registry.register(p);

        new HeartbeatScheduler(registry).flushOnShutdown();

        assertEquals(1, store.heartbeats.size());
        assertEquals("h1", store.heartbeats.get(0).hostname());
    }

    static class Store implements NodeStore {
        final List<Heartbeat> heartbeats = new ArrayList<>();

        @Override
        public List<Node> loadAll() {
            return List.of();
        }

        @Override
        public void upsert(Node node) {
        }

        @Override
        public void flushHeartbeats(List<Heartbeat> states) {
            heartbeats.addAll(states);
        }
    }
}
