package com.inspur.beichen.node;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 节点 Agent 升级队列：持续下发直到 SHA256 匹配或超时清理。 */
class NodeRegistryUpgradeTest {

    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private final NodeRegistry nodes = new NodeRegistry(new NodeStore() {
        @Override public List<Node> loadAll() { return List.of(); }
        @Override public void upsert(Node node) { }
        @Override public void flushHeartbeats(List<Heartbeat> states) { }
    }, clock::get);

    @Test
    void consumeWithoutTaskDoesNothing() {
        assertFalse(nodes.consumeUpgrade("web-01", "v1", "sha-1"));
    }

    @Test
    void keepsQueueingUntilAgentShaMatches() {
        nodes.requestUpgrade("web-01", "target-sha", "v2");

        assertTrue(nodes.consumeUpgrade("web-01", "v1", "old-sha"), "SHA 未匹配应继续下发");
        clock.addAndGet(30_000);
        assertTrue(nodes.consumeUpgrade("web-01", "v1", "old-sha"), "持续下发");

        assertFalse(nodes.consumeUpgrade("web-01", "v2", "target-sha"), "匹配目标摘要即视为升级成功");
        assertFalse(nodes.consumeUpgrade("web-01", "v2", "target-sha"), "成功后任务已清理");
    }

    @Test
    void expiresTaskAfterTenMinutes() {
        nodes.requestUpgrade("web-01", "target-sha", "v2");
        clock.addAndGet(10 * 60_000 + 1);

        assertFalse(nodes.consumeUpgrade("web-01", "v1", "old-sha"), "超时任务不再下发");
        assertFalse(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
    }

    @Test
    void removingNodeClearsPendingUpgrade() {
        nodes.requestUpgrade("web-01", "target-sha", "v2");
        nodes.remove("web-01");

        assertFalse(nodes.consumeUpgrade("web-01", "v1", "old-sha"));
    }
}
