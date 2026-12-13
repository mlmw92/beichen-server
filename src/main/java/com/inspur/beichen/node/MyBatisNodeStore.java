package com.inspur.beichen.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

@Repository
public class MyBatisNodeStore implements NodeStore {

    private final NodeMapper mapper;
    private final ObjectMapper om = new ObjectMapper();

    public MyBatisNodeStore(NodeMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<Node> loadAll() {
        return mapper.loadRows().stream().map(this::toNode).toList();
    }

    @Override
    public void upsert(Node node) {
        mapper.upsertRaw(toRow(node));
    }

    @Override
    public void flushHeartbeats(List<Heartbeat> states) {
        for (Heartbeat s : states) {
            mapper.heartbeat(s.hostname(), s.status(), s.lastSeen(), System.currentTimeMillis());
        }
    }

    @Override
    public void delete(String hostname) {
        mapper.delete(hostname);
    }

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

    private <T> T parse(String json, TypeReference<T> type) {
        if (json == null || json.isBlank()) return null;
        try {
            return om.readValue(json, type);
        } catch (Exception e) {
            return null;
        }
    }

    private String json(Object value) {
        if (value == null) return null;
        try {
            return om.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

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
