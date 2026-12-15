package com.inspur.beichen.node;

import com.inspur.beichen.ingest.ReportPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

@Component
public class NodeRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(NodeRegistry.class);
    private static final long UPGRADE_TIMEOUT_MS = 10 * 60_000L;

    private record UpgradeTask(String targetSha, String targetVersion, long createdAt, int retries) {
    }

    private final NodeStore store;
    private final LongSupplier clock;
    private final Map<String, Node> nodes = new ConcurrentHashMap<>();
    private final Map<String, ReportPayload> lastPayloads = new ConcurrentHashMap<>();
    private final Set<String> dirtyHeartbeats = ConcurrentHashMap.newKeySet();
    private final Map<String, UpgradeTask> upgradeQueue = new ConcurrentHashMap<>();

    @Autowired
    public NodeRegistry(NodeStore store) {
        this(store, System::currentTimeMillis);
    }

    public NodeRegistry(NodeStore store, LongSupplier clock) {
        this.store = store;
        this.clock = clock == null ? System::currentTimeMillis : clock;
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
        upgradeQueue.remove(hostname);
        store.delete(hostname);
    }

    /**
     * 标记节点待升级：Agent 上报的二进制 SHA256 与目标一致前持续下发 upgrade 指令。
     * 队列仅在内存中保存，与 Go 版一致（重启后需重新点击升级）。
     */
    public synchronized void requestUpgrade(String hostname, String targetSha, String targetVersion) {
        upgradeQueue.put(hostname, new UpgradeTask(targetSha, targetVersion, clock.getAsLong(), 0));
    }

    /**
     * 检查节点是否需要升级指令：超时放弃、SHA 匹配视为成功，其余累加次数并返回 true。
     */
    public synchronized boolean consumeUpgrade(String hostname, String agentVersion, String agentSha) {
        UpgradeTask task = upgradeQueue.get(hostname);
        if (task == null) {
            return false;
        }
        if (clock.getAsLong() - task.createdAt() > UPGRADE_TIMEOUT_MS) {
            LOG.warn("升级任务超时，移除: node={}, targetVersion={}, agentVersion={}",
                    hostname, task.targetVersion(), agentVersion);
            upgradeQueue.remove(hostname);
            return false;
        }
        if (task.targetSha() != null && !task.targetSha().isEmpty()
                && task.targetSha().equals(agentSha)) {
            LOG.info("agent 升级成功: node={}, version={}, targetSHA={}",
                    hostname, agentVersion, task.targetSha());
            upgradeQueue.remove(hostname);
            return false;
        }
        upgradeQueue.put(hostname, new UpgradeTask(task.targetSha(), task.targetVersion(),
                task.createdAt(), task.retries() + 1));
        return true;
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
