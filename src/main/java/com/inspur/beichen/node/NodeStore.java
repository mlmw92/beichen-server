package com.inspur.beichen.node;

import java.util.List;

/** 节点持久化接口：注册信息 upsert 与心跳状态批量刷新分离，降低写放大。 */
public interface NodeStore {
    /**
     * 待落库的心跳状态。
     *
     * @param hostname 主机名
     * @param status   在线状态
     * @param lastSeen 最近心跳时间
     */
    record Heartbeat(String hostname, String status, long lastSeen) {
    }

    /** 加载全部节点。 */
    List<Node> loadAll();

    /** 插入或更新节点注册信息。 */
    void upsert(Node node);

    /** 批量刷新心跳状态。 */
    void flushHeartbeats(List<Heartbeat> states);

    /** 删除节点；内存/测试实现可保持空操作。 */
    default void delete(String hostname) {
    }
}
