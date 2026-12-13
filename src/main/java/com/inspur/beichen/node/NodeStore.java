package com.inspur.beichen.node;

import java.util.List;

public interface NodeStore {
    record Heartbeat(String hostname, String status, long lastSeen) {
    }

    List<Node> loadAll();

    void upsert(Node node);

    void flushHeartbeats(List<Heartbeat> states);

    /** 删除节点；内存/测试实现可保持空操作。 */
    default void delete(String hostname) {
    }
}
