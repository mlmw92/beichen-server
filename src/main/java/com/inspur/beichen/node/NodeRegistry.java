package com.inspur.beichen.node;

import com.inspur.beichen.ingest.ReportPayload;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class NodeRegistry {

    private final NodeStore store;
    private final Map<String, Node> nodes = new ConcurrentHashMap<>();
    private final Map<String, ReportPayload> lastPayloads = new ConcurrentHashMap<>();
    private final Set<String> dirtyHeartbeats = ConcurrentHashMap.newKeySet();

    public NodeRegistry(NodeStore store) {
        this.store = store;
        for (Node n : store.loadAll()) {
            nodes.put(n.hostname, n);
        }
    }

    public synchronized void register(ReportPayload p) {
        if (p.node == null || p.node.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Node n = nodes.get(p.node);
        boolean registrationChanged = false;
        if (n == null) {
            n = new Node();
            n.hostname = p.node;
            n.createdAt = now;
            n.group = p.group == null || p.group.isBlank() ? "default" : p.group;
            nodes.put(p.node, n);
            registrationChanged = true;
        }
        if (!Objects.equals(n.ip, p.ip)) {
            n.ip = p.ip;
            registrationChanged = true;
        }
        if (!Objects.equals(n.os, p.os)) {
            n.os = p.os;
            registrationChanged = true;
        }
        if (!Objects.equals(n.arch, p.arch)) {
            n.arch = p.arch;
            registrationChanged = true;
        }
        if (p.mode != null && !p.mode.isBlank() && !Objects.equals(n.mode, p.mode)) {
            n.mode = p.mode;
            registrationChanged = true;
        }
        if (n.group == null || n.group.isBlank()) {
            n.group = p.group == null || p.group.isBlank() ? "default" : p.group;
            registrationChanged = true;
        }
        if (p.labels != null && !Objects.equals(n.labels, p.labels)) {
            n.labels = p.labels;
            registrationChanged = true;
        }
        if (p.version != null && !p.version.isBlank() && !Objects.equals(n.version, p.version)) {
            n.version = p.version;
            registrationChanged = true;
        }
        if (p.hostInfo != null && !Objects.equals(n.hostInfo, p.hostInfo)) {
            n.hostInfo = p.hostInfo;
            registrationChanged = true;
        }
        if (p.capabilities != null && !Objects.equals(n.logSources, p.capabilities.logSources)) {
            n.logSources = p.capabilities.logSources;
            registrationChanged = true;
        }
        n.status = "online";
        n.lastSeen = now;
        lastPayloads.put(p.node, p);
        dirtyHeartbeats.add(p.node);
        if (registrationChanged) {
            store.upsert(n);
        }
    }

    public synchronized void setGroup(String hostname, String group) {
        Node n = nodes.get(hostname);
        if (n != null) {
            n.group = group;
            store.upsert(n);
        }
    }

    public synchronized void setDisplayName(String hostname, String displayName) {
        Node n = nodes.get(hostname);
        if (n != null) {
            n.displayName = displayName;
            store.upsert(n);
        }
    }

    public synchronized void remove(String hostname) {
        nodes.remove(hostname);
        lastPayloads.remove(hostname);
        dirtyHeartbeats.remove(hostname);
        store.delete(hostname);
    }

    /** 将超过阈值未上报的在线节点标记为 offline；状态变化在下一轮心跳落库。 */
    public synchronized void offlineStale(long thresholdMs) {
        long now = System.currentTimeMillis();
        for (Node n : nodes.values()) {
            if ("online".equals(n.status) && now - n.lastSeen > thresholdMs) {
                n.status = "offline";
                dirtyHeartbeats.add(n.hostname);
            }
        }
    }

    public Optional<Node> get(String hostname) {
        return Optional.ofNullable(nodes.get(hostname));
    }

    public List<Node> listHostNodes() {
        return nodes.values().stream()
                .filter(n -> !"edge".equals(n.mode) && !"hub".equals(n.mode))
                .sorted(Comparator.comparing(n -> n.hostname))
                .toList();
    }

    public ReportPayload lastPayload(String hostname) {
        return lastPayloads.get(hostname);
    }

    public synchronized void flushHeartbeats() {
        List<NodeStore.Heartbeat> states = new ArrayList<>();
        for (String name : dirtyHeartbeats) {
            Node n = nodes.get(name);
            if (n != null) {
                states.add(new NodeStore.Heartbeat(n.hostname, n.status, n.lastSeen));
            }
        }
        dirtyHeartbeats.clear();
        if (!states.isEmpty()) {
            store.flushHeartbeats(states);
        }
    }
}
