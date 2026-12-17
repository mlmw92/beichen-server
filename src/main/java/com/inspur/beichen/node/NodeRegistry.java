package com.inspur.beichen.node;

import com.inspur.beichen.ingest.ReportPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** 节点内存注册表：维护节点在线状态、最近上报、心跳脏标记与待升级队列。 */
@Component
public class NodeRegistry {

    /** 日志记录器。 */
    private static final Logger LOG = LoggerFactory.getLogger(NodeRegistry.class);
    /** 升级任务超时时间：10 分钟未完成则放弃。 */
    private static final long UPGRADE_TIMEOUT_MS = 10 * 60_000L;

    /**
     * 待下发的 Agent 升级任务。
     *
     * @param targetSha     目标二进制 SHA-256
     * @param targetVersion 目标版本号
     * @param createdAt     任务创建时间
     * @param retries       已下发次数
     */
    private record UpgradeTask(String targetSha, String targetVersion, long createdAt, int retries) {
    }

    /** 节点持久化存储。 */
    private final NodeStore store;
    /** 时钟源（便于测试控制时间）。 */
    private final LongSupplier clock;
    /** 内存节点表：hostname -> Node。 */
    private final Map<String, Node> nodes = new ConcurrentHashMap<>();
    /** 最近一次上报载荷：hostname -> ReportPayload。 */
    private final Map<String, ReportPayload> lastPayloads = new ConcurrentHashMap<>();
    /** 心跳/状态已变化但尚未落库的节点名集合。 */
    private final Set<String> dirtyHeartbeats = ConcurrentHashMap.newKeySet();
    /** 待升级任务队列：hostname -> UpgradeTask（仅内存保存）。 */
    private final Map<String, UpgradeTask> upgradeQueue = new ConcurrentHashMap<>();

    /** 使用系统时钟构造并加载持久化节点。 */
    @Autowired
    public NodeRegistry(NodeStore store) {
        this(store, System::currentTimeMillis);
    }

    /** 指定时钟源构造并从存储加载全部节点。 */
    public NodeRegistry(NodeStore store, LongSupplier clock) {
        this.store = store;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        for (Node n : store.loadAll()) {
            nodes.put(n.hostname, n);
        }
    }

    /**
     * 处理 Agent 上报：首次出现时注册节点，更新变化的基础信息并标记 online；
     * 仅在注册信息变化时立即 upsert，心跳状态通过 dirtyHeartbeats 延后批量落库。
     */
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
            // 新节点初始 mode 置空串而非 null，避免状态库 NOT NULL 约束导致首次上报失败；
            // 旧 Agent 未携带 mode 时与 Go 版一致保留空串。
            n.mode = "";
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
        // 仅接受已知运行模式，避免异常值污染节点列表的 edge/hub 过滤逻辑。
        if ("collect".equals(p.mode) || "edge".equals(p.mode) || "hub".equals(p.mode)) {
            if (!Objects.equals(n.mode, p.mode)) {
                n.mode = p.mode;
                registrationChanged = true;
            }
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

    /** 修改节点分组并立即持久化；节点不存在时忽略。 */
    public synchronized void setGroup(String hostname, String group) {
        Node n = nodes.get(hostname);
        if (n != null) {
            n.group = group;
            store.upsert(n);
        }
    }

    /** 修改节点显示名并立即持久化；节点不存在时忽略。 */
    public synchronized void setDisplayName(String hostname, String displayName) {
        Node n = nodes.get(hostname);
        if (n != null) {
            n.displayName = displayName;
            store.upsert(n);
        }
    }

    /** 从内存与存储中删除节点，同时清理最近上报、心跳标记与升级队列。 */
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

    /** 按主机名查询节点。 */
    public Optional<Node> get(String hostname) {
        return Optional.ofNullable(nodes.get(hostname));
    }

    /** 列出主机节点（排除 edge/hub 代理模式），按主机名排序。 */
    public List<Node> listHostNodes() {
        return nodes.values().stream()
                .filter(n -> !"edge".equals(n.mode) && !"hub".equals(n.mode))
                .sorted(Comparator.comparing(n -> n.hostname))
                .toList();
    }

    /** 返回节点最近一次上报的原始载荷。 */
    public ReportPayload lastPayload(String hostname) {
        return lastPayloads.get(hostname);
    }

    /** 把脏心跳集合批量写入存储，随后清空集合；仅提交当前仍存在的节点。 */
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
