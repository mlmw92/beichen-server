package com.inspur.beichen.runtime;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HeartbeatScheduler {

    private final NodeRegistry nodes;
    private final long offlineThresholdMs;

    public HeartbeatScheduler(NodeRegistry nodes) {
        this(nodes, 60_000L);
    }

    @Autowired
    public HeartbeatScheduler(NodeRegistry nodes, LegacyConfig cfg) {
        this(nodes, (cfg.offlineTimeout() > 0 ? cfg.offlineTimeout() : 60) * 1000L);
    }

    public HeartbeatScheduler(NodeRegistry nodes, long offlineThresholdMs) {
        this.nodes = nodes;
        this.offlineThresholdMs = offlineThresholdMs;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void flush() {
        nodes.offlineStale(offlineThresholdMs);
        nodes.flushHeartbeats();
    }

    @PreDestroy
    public void flushOnShutdown() {
        nodes.flushHeartbeats();
    }
}
