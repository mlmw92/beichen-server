package com.inspur.beichen.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/** 节点状态库实现：通过 MyBatis 读写 nodes 表，JSON 字段序列化后存储。 */
@Repository
public class MyBatisNodeStore implements NodeStore {

    /** MyBatis 节点 Mapper。 */
    private final NodeMapper mapper;
    /** JSON 列序列化器。 */
    private final ObjectMapper om = new ObjectMapper();

    /** 注入节点 Mapper。 */
    public MyBatisNodeStore(NodeMapper mapper) {
        this.mapper = mapper;
    }

    /** 加载全部节点并反序列化 JSON 列。 */
    @Override
    public List<Node> loadAll() {
        return mapper.loadRows().stream().map(this::toNode).toList();
    }

    /** 插入或更新节点（不存在时创建，存在时更新字段并保留较大的 last_seen）。 */
    @Override
    public void upsert(Node node) {
        mapper.upsertRaw(toRow(node));
    }

    /** 批量更新节点状态与心跳时间。 */
    @Override
    public void flushHeartbeats(List<Heartbeat> states) {
        for (Heartbeat s : states) {
            mapper.heartbeat(s.hostname(), s.status(), s.lastSeen(), System.currentTimeMillis());
        }
    }

    /** 按主机名删除节点。 */
    @Override
    public void delete(String hostname) {
        mapper.delete(hostname);
    }

    /** 把数据库行转换为 Node，JSON 列解析失败时对应字段为 null。 */
    private Node toNode(NodeRow r) {
        Node n = new Node();
        n.hostname = r.hostname;
        n.mode = r.mode;
        n.displayName = r.displayName;
        n.ip = r.ip;
        n.os = r.os;
        n.arch = r.arch;
        n.group = r.groupName;
        n.version = r.version;
        n.status = r.status;
        n.lastSeen = r.lastSeen;
        n.createdAt = r.createdAt;
        n.labels = parse(r.labelsJson, new TypeReference<Map<String, String>>() { });
        n.hostInfo = parse(r.hostInfoJson, new TypeReference<com.inspur.beichen.ingest.HostInfo>() { });
        n.logSources = parse(r.logSourcesJson, new TypeReference<List<String>>() { });
        return n;
    }

    /** 把 Node 转换为数据库行，复杂字段序列化为 JSON 并刷新 updatedAt。 */
    private NodeRow toRow(Node n) {
        NodeRow r = new NodeRow();
        r.hostname = n.hostname;
        r.mode = n.mode;
        r.displayName = n.displayName;
        r.ip = n.ip;
        r.os = n.os;
        r.arch = n.arch;
        r.groupName = n.group;
        r.labelsJson = json(n.labels);
        r.version = n.version;
        r.hostInfoJson = json(n.hostInfo);
        r.logSourcesJson = json(n.logSources);
        r.status = n.status;
        r.lastSeen = n.lastSeen;
        r.createdAt = n.createdAt;
        r.updatedAt = System.currentTimeMillis();
        return r;
    }

    /** 解析 JSON 列；为空或解析失败返回 null，避免脏数据阻断节点加载。 */
    private <T> T parse(String json, TypeReference<T> type) {
        if (json == null || json.isBlank()) return null;
        try {
            return om.readValue(json, type);
        } catch (Exception e) {
            return null;
        }
    }

    /** 把对象序列化为 JSON；null 保持 null，序列化失败抛出 IllegalStateException。 */
    private String json(Object value) {
        if (value == null) return null;
        try {
            return om.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** nodes 表的扁平行结构，JSON 列以字符串形式存放。 */
    public static class NodeRow {
        public String hostname;
        public String mode;
        public String displayName;
        public String ip;
        public String os;
        public String arch;
        public String groupName;
        public String labelsJson;
        public String version;
        public String hostInfoJson;
        public String logSourcesJson;
        public String status;
        public long lastSeen;
        public long createdAt;
        public long updatedAt;
    }
}
