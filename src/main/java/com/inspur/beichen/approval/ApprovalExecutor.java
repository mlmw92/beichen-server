package com.inspur.beichen.approval;

import com.inspur.beichen.container.DockerService;
import com.inspur.beichen.container.K8sService;
import com.inspur.beichen.node.AgentUpgradeService;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.ops.OpsService;
import com.inspur.beichen.security.DefenseCommand;
import com.inspur.beichen.security.DefenseStore;
import com.inspur.beichen.security.DefenseTask;
import com.inspur.beichen.upgrade.UpgradeException;
import com.inspur.beichen.upgrade.UpgradeManager;
import com.inspur.beichen.upgrade.UpgradeTask;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 批准后按审批单里记录的**申请人身份与参数**执行动作，而不是按审批人身份执行。
 *
 * <p>ops 任务里的 operator 因此是申请人：界面上“谁要做的”与审计里“谁批的”是两个问题。</p>
 */
public class ApprovalExecutor {

    /** 防护指令存储。 */
    private final DefenseStore defense;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 运维任务服务。 */
    private final OpsService ops;
    /** Agent 升级服务。 */
    private final AgentUpgradeService agentUpgrade;
    /** Docker 管理面服务。 */
    private final DockerService docker;
    /** K8s 直连服务。 */
    private final K8sService k8s;
    /** Server 自身升级管理器；为 null 或未启用时，system:upgrade 审批执行失败。 */
    private final UpgradeManager upgrade;

    /** 仅支持防护与运维动作的构造器。 */
    public ApprovalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops) {
        this(defense, nodes, ops, null, null, null, null);
    }

    /** 增加 Agent 升级能力的构造器。 */
    public ApprovalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                            AgentUpgradeService agentUpgrade) {
        this(defense, nodes, ops, agentUpgrade, null, null, null);
    }

    /** 增加 Docker 管理面能力的构造器。 */
    public ApprovalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                            AgentUpgradeService agentUpgrade, DockerService docker) {
        this(defense, nodes, ops, agentUpgrade, docker, null, null);
    }

    /** 增加 K8s 直连能力的构造器。 */
    public ApprovalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                            AgentUpgradeService agentUpgrade, DockerService docker, K8sService k8s) {
        this(defense, nodes, ops, agentUpgrade, docker, k8s, null);
    }

    /** 全能力构造器。 */
    public ApprovalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                            AgentUpgradeService agentUpgrade, DockerService docker, K8sService k8s,
                            UpgradeManager upgrade) {
        this.defense = defense;
        this.nodes = nodes;
        this.ops = ops;
        this.agentUpgrade = agentUpgrade;
        this.docker = docker;
        this.k8s = k8s;
        this.upgrade = upgrade;
    }

    /** 按审批入口分发到对应执行器，返回任务/批次标识。 */
    public String execute(ApprovalRequest req) {
        if (req == null) {
            throw new IllegalStateException("审批单为空");
        }
        return switch (req.kind == null ? "" : req.kind) {
            case ApprovalConfig.ENTRY_DEFENSE -> executeDefense(req);
            case ApprovalConfig.ENTRY_OPS_WRITE -> executeOps(req);
            case ApprovalConfig.ENTRY_AGENT_UPGRADE -> executeAgentUpgrade(req);
            case ApprovalConfig.ENTRY_DOCKER_WRITE -> executeDocker(req);
            case ApprovalConfig.ENTRY_SYSTEM_UPGRADE -> executeSystemUpgrade(req);
            default -> throw new IllegalStateException("审批入口尚未启用: " + req.kind);
        };
    }

    /**
     * 执行已批准的 Server 升级/回退：Extra 含 version 时走回退，否则应用当前待升级包。
     * 返回升级任务号；调用方先落已执行状态，随后服务才重启。
     */
    private String executeSystemUpgrade(ApprovalRequest req) {
        if (upgrade == null || !upgrade.isEnabled()) {
            throw new IllegalStateException("升级功能未启用");
        }
        String version = req.extra == null ? "" : req.extra.getOrDefault("version", "");
        String operator = req.requester == null ? "" : req.requester;
        try {
            UpgradeTask task = version != null && !version.isEmpty()
                    ? upgrade.rollbackTo(version, operator)
                    : upgrade.apply(operator);
            return task == null || task.id == null ? "" : task.id;
        } catch (UpgradeException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** 执行已批准的 Docker 写操作：Server 直连 daemon，按审批单里的端点与参数重新解析。 */
    private String executeDocker(ApprovalRequest req) {
        if (docker == null) {
            throw new IllegalStateException("Docker 管理面未启用");
        }
        docker.executeApproved(req.params);
        return "docker-" + Long.toString(System.currentTimeMillis(), 36);
    }

    /**
     * 执行已批准的 Agent 升级：执行时重新解析 CDN 中的二进制摘要，
     * 避免审批期间 Server 升级后仍用申请时的旧摘要把节点升到已不存在的版本。
     */
    private String executeAgentUpgrade(ApprovalRequest req) {
        if (agentUpgrade == null) {
            throw new IllegalStateException("升级功能未启用");
        }
        List<String> targets = req.targets();
        if (targets.isEmpty()) {
            throw new IllegalStateException("审批单缺少目标节点");
        }
        int queued = 0;
        for (String name : targets) {
            Node nd = nodes == null ? null : nodes.get(name).orElse(null);
            if (nd == null) {
                continue;
            }
            String targetSha;
            try {
                targetSha = agentUpgrade.targetSha(nd);
            } catch (RuntimeException e) {
                continue;
            }
            agentUpgrade.queueUpgrade(name, targetSha);
            queued++;
        }
        if (queued == 0) {
            throw new IllegalStateException("没有任何节点被标记升级（节点不存在或 CDN 缺少对应架构的二进制）");
        }
        return "agent-upgrade:" + queued;
    }

    /** 执行已批准的防护处置：校验节点在线与能力后创建防护指令，并将申请人 IP 加入白名单避免误封。 */
    private String executeDefense(ApprovalRequest req) {
        if (defense == null) {
            throw new IllegalStateException("防护功能未启用");
        }
        String action = req.extra == null ? "" : req.extra.getOrDefault("action", "");
        if (action.isEmpty()) {
            throw new IllegalStateException("审批单缺少处置动作");
        }
        if (req.node == null || req.node.isEmpty()) {
            throw new IllegalStateException("审批单缺少目标节点");
        }
        Node node = nodes == null ? null : nodes.get(req.node).orElse(null);
        if (node == null) {
            throw new IllegalStateException("节点 " + req.node + " 不存在");
        }
        if (!"online".equals(node.status)) {
            throw new IllegalStateException("节点 " + req.node + " 当前不在线，无法下发防护指令");
        }
        if (!defense.getCap(req.node)) {
            throw new IllegalStateException("节点 " + req.node + " 的 Agent 不支持防护指令");
        }
        List<String> ignoreIPs = new ArrayList<>();
        ignoreIPs.add("127.0.0.1");
        ignoreIPs.add("::1");
        if (req.requesterIP != null && !req.requesterIP.isEmpty()) {
            ignoreIPs.add(normalizeWhitelistIP(req.requesterIP));
        }
        DefenseCommand cmd = new DefenseCommand();
        cmd.id = genDefenseTaskId(req.node);
        cmd.type = action;
        cmd.node = req.node;
        cmd.ignoreIPs = ignoreIPs;
        cmd.createdAt = System.currentTimeMillis();
        DefenseTask task = defense.create(cmd, req.requester, req.requesterIP);
        return task.id;
    }

    /** 执行已批准的运维动作：容器写动作走 K8s 直连，其余按目标数量创建单条或批量任务。 */
    private String executeOps(ApprovalRequest req) {
        if (isContainerWriteKind(req.opsKind)) {
            return executeK8s(req);
        }
        if (ops == null) {
            throw new IllegalStateException("下行操作通道未启用");
        }
        List<String> targets = req.targets();
        if (targets.isEmpty()) {
            throw new IllegalStateException("审批单缺少目标节点");
        }
        if (req.opsKind == null || req.opsKind.isEmpty()) {
            throw new IllegalStateException("审批单缺少 ops 动作名");
        }
        if (targets.size() > 1) {
            OpsService.BatchResult result = ops.createBatch(targets, req.opsKind, req.params,
                    req.requester, req.requesterIP, req.reason);
            if (result.created() == 0) {
                throw new IllegalStateException("没有任何节点可以下发（原因见批量结果）");
            }
            return result.batchId();
        }
        return ops.create(targets.get(0), req.opsKind, req.params,
                req.requester, req.requesterIP, req.reason).id;
    }

    /** 判断是否为容器写操作（重启/扩缩容/删除），此类动作走 K8s 直连。 */
    private static boolean isContainerWriteKind(String kind) {
        return "container.restart".equals(kind) || "container.scale".equals(kind)
                || "container.delete".equals(kind);
    }

    /** 执行已批准的 K8s 写操作：Server 直连 apiserver，不创建下行任务。 */
    private String executeK8s(ApprovalRequest req) {
        if (k8s == null) {
            throw new IllegalStateException("K8s 直连未启用（缺少 k8s-live.yaml 配置）");
        }
        Map<String, String> p = req.params == null ? Map.of() : req.params;
        String cluster = p.getOrDefault("cluster", "");
        String namespace = p.getOrDefault("namespace", "");
        String kind = p.getOrDefault("kind", "");
        String name = p.getOrDefault("name", "");
        int replicas = 0;
        String rawReplicas = p.get("replicas");
        if (rawReplicas != null) {
            try {
                replicas = Integer.parseInt(rawReplicas.trim());
            } catch (NumberFormatException ignored) {
                // 交由服务侧按非法副本数报错
            }
        }
        switch (req.opsKind == null ? "" : req.opsKind) {
            case "container.restart" -> k8s.restartWorkload(cluster, namespace, kind, name);
            case "container.scale" -> k8s.scaleWorkload(cluster, namespace, kind, name, replicas);
            case "container.delete" -> k8s.deletePod(cluster, namespace, name);
            default -> throw new IllegalStateException("未知的容器写动作");
        }
        return "k8s-" + Long.toString(System.currentTimeMillis(), 36);
    }

    /** 归一化 IP 字符串：去掉 IPv4 端口或 IPv6 方括号与端口，保留裸 IPv6 地址。 */
    static String normalizeWhitelistIP(String ip) {
        if (ip == null) {
            return "";
        }
        String out = ip.strip();
        int i = out.lastIndexOf(':');
        if (i >= 0) {
            if (out.substring(0, i).indexOf(':') < 0) {
                out = out.substring(0, i);
            } else if (out.startsWith("[")) {
                int end = out.indexOf(']');
                if (end > 0) {
                    out = out.substring(1, end);
                }
            }
        }
        return out;
    }

    /** 生成防护指令 ID（dfn-<nanoTime>-<随机数>）。 */
    static String genDefenseTaskId(String node) {
        return String.format("dfn-%d-%06x", System.nanoTime(),
                ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
    }
}
