package com.inspur.beichen.runtime;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 节点心跳与离线状态定时刷新器：每 30 秒把超时未上报的节点标为离线，
 * 并把内存中的心跳时间批量落库；停机前再做一次落库，减少状态丢失。
 */
@Component
public class HeartbeatScheduler {

    /** 内存节点注册表。 */
    private final NodeRegistry nodes;
    /** 判定离线的心跳超时阈值（毫秒）。 */
    private final long offlineThresholdMs;

    /** 默认 60 秒超时的构造器（便于单测直接构造）。 */
    public HeartbeatScheduler(NodeRegistry nodes) {
        this(nodes, 60_000L);
    }

    /** 从 LegacyConfig.offlineTimeout（秒，非法值回退 60 秒）派生离线阈值。 */
    @Autowired
    public HeartbeatScheduler(NodeRegistry nodes, LegacyConfig cfg) {
        this(nodes, (cfg.offlineTimeout() > 0 ? cfg.offlineTimeout() : 60) * 1000L);
    }

    /** 指定离线阈值的构造器。 */
    public HeartbeatScheduler(NodeRegistry nodes, long offlineThresholdMs) {
        this.nodes = nodes;
        this.offlineThresholdMs = offlineThresholdMs;
    }

    /** 定时执行：标记超时离线节点并刷新心跳持久化。 */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void flush() {
        nodes.offlineStale(offlineThresholdMs);
        nodes.flushHeartbeats();
    }

    /** 应用关闭前把未落库的心跳时间写回状态库。 */
    @PreDestroy
    public void flushOnShutdown() {
        nodes.flushHeartbeats();
    }
}
