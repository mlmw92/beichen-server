package com.inspur.beichen.ingest;

import com.inspur.beichen.alert.SecurityEventQueue;
import com.inspur.beichen.asset.AssetDiscovery;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.nginxaccess.NginxAccessWindow;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.ops.OpsService;
import com.inspur.beichen.ops.OpsStore;
import com.inspur.beichen.ops.OpsTask;
import com.inspur.beichen.security.DefenseCommand;
import com.inspur.beichen.security.DefenseCommandResult;
import com.inspur.beichen.security.DefenseStatus;
import com.inspur.beichen.security.DefenseStore;
import com.inspur.beichen.security.GuardRisk;
import com.inspur.beichen.security.SecurityBaseline;
import com.inspur.beichen.security.SecurityBaselineItem;
import com.inspur.beichen.security.SecurityEvent;
import com.inspur.beichen.security.SecurityStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 上行入口：接收全量上报，分发节点注册、指标写入、安全、资产、运维与升级指令。 */
@RestController
public class IngestController {

    /** Agent 密钥校验器。 */
    private final AgentAuth agentAuth;
    /** 节点注册表。 */
    private final NodeRegistry nodes;
    /** 指标富化器。 */
    private final MetricEnricher enricher;
    /** 时序库写入客户端。 */
    private final RemoteWriteClient remoteWrite;
    /** 运维任务服务（可选）。 */
    private OpsService ops;
    /** 资产发现服务（可选）。 */
    private AssetDiscovery assetDiscovery;
    /** 安全事件队列（可选）。 */
    private SecurityEventQueue securityEvents;
    /** 安全状态存储（可选）。 */
    private SecurityStore securityStore;
    /** 防护任务存储（可选）。 */
    private DefenseStore defenseStore;
    /** Nginx 访问日志聚合窗口（可选）。 */
    private NginxAccessWindow nginxAccessWindow;

    /** 注入上报处理必需依赖。 */
    public IngestController(AgentAuth agentAuth, NodeRegistry nodes,
                            MetricEnricher enricher, RemoteWriteClient remoteWrite) {
        this.agentAuth = agentAuth;
        this.nodes = nodes;
        this.enricher = enricher;
        this.remoteWrite = remoteWrite;
    }

    /** 可选注入运维服务。 */
    @Autowired(required = false)
    public void setOps(OpsService ops) {
        this.ops = ops;
    }

    /** 可选注入资产发现服务。 */
    @Autowired(required = false)
    public void setAssetDiscovery(AssetDiscovery assetDiscovery) {
        this.assetDiscovery = assetDiscovery;
    }

    /** 可选注入安全事件队列。 */
    @Autowired(required = false)
    public void setSecurityEvents(SecurityEventQueue securityEvents) {
        this.securityEvents = securityEvents;
    }

    /** 可选注入安全状态存储。 */
    @Autowired(required = false)
    public void setSecurityStore(SecurityStore securityStore) {
        this.securityStore = securityStore;
    }

    /** 可选注入防护任务存储。 */
    @Autowired(required = false)
    public void setDefenseStore(DefenseStore defenseStore) {
        this.defenseStore = defenseStore;
    }

    /** 可选注入 Nginx 访问日志聚合窗口。 */
    @Autowired(required = false)
    public void setNginxAccessWindow(NginxAccessWindow nginxAccessWindow) {
        this.nginxAccessWindow = nginxAccessWindow;
    }

    /**
     * 处理 Agent 全量上报：校验密钥与 node 必填，注册节点，保存安全/资产/运维结果，
     * 富化并写入指标，最后在响应中携带待执行的防护、运维或升级指令。
     */
    @PostMapping("/api/v1/report")
    public ResponseEntity<Map<String, Object>> report(
            @RequestHeader(value = "X-Agent-Secret", required = false) String secret,
            @RequestBody ReportPayload payload) {
        if (!agentAuth.authorized(secret)) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        if (payload.node == null || payload.node.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "node is required"));
        }
        nodes.register(payload);
        if (securityEvents != null) {
            securityEvents.add(payload.securityEvents);
        }
        applySecurity(payload);
        if (assetDiscovery != null) {
            assetDiscovery.discover(payload);
        }
        if (ops != null) {
            if (payload.capabilities != null) {
                ops.saveCaps(payload.node, payload.capabilities.ops);
            }
            if (payload.opsResult != null) {
                ReportPayload.OpsResult r = payload.opsResult;
                ops.applyResult(new OpsStore.OpsResult(r.commandId, r.state, r.message,
                        r.data, r.json, r.at, r.durationMs));
            }
        }
        List<Metric> metrics = enricher.enrich(payload);
        remoteWrite.write(metrics);
        // Nginx 访问日志统计：写入指标后同步喂入访问分析窗口；上报体未带 node 时按外层 node 回填
        if (nginxAccessWindow != null && payload.nginxAccessStats != null && !payload.nginxAccessStats.isEmpty()) {
            for (ReportPayload.NginxAccessStat stat : payload.nginxAccessStats) {
                if (stat != null && (stat.node == null || stat.node.isBlank())) {
                    stat.node = payload.node;
                }
            }
            nginxAccessWindow.add(payload.nginxAccessStats);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        if (defenseStore != null && payload.capabilities != null && payload.capabilities.defense) {
            DefenseCommand command = defenseStore.take(payload.node);
            if (command != null) {
                body.put("defense", command);
            }
        }
        if (ops != null && payload.capabilities != null
                && payload.capabilities.ops != null && !payload.capabilities.ops.isEmpty()) {
            OpsTask task = ops.take(payload.node, payload.capabilities.ops);
            if (task != null) {
                Map<String, Object> command = new LinkedHashMap<>();
                command.put("id", task.id);
                command.put("node", task.node);
                command.put("kind", task.kind);
                command.put("params", task.params);
                command.put("createdAt", task.createdAt);
                command.put("expireAt", task.expireAt);
                if (task.fileBlob != null) {
                    command.put("file", task.fileBlob);
                }
                body.put("ops", command);
            }
        }
        // 若节点仍在升级队列且 Agent 二进制 SHA256 未达标，持续下发 upgrade 指令。
        if (nodes.consumeUpgrade(payload.node, payload.version, payload.binSHA256)) {
            body.put("command", "upgrade");
        }
        return ResponseEntity.ok(body);
    }

    /** 转换并保存安全事件/基线/护栏风险/防护状态与防护任务执行结果，并清理超时任务。 */
    private void applySecurity(ReportPayload payload) {
        if (securityStore != null) {
            boolean hasEvents = payload.securityEvents != null && !payload.securityEvents.isEmpty();
            if (hasEvents || payload.securityBaseline != null) {
                List<SecurityEvent> events = new ArrayList<>();
                if (payload.securityEvents != null) {
                    for (ReportPayload.SecurityEvent source : payload.securityEvents) {
                        if (source != null) {
                            events.add(convertEvent(source, payload));
                        }
                    }
                }
                SecurityBaseline baseline = payload.securityBaseline == null
                        ? null : convertBaseline(payload.securityBaseline, payload);
                securityStore.ingest(payload.node, events, baseline);
            }
            List<GuardRisk> risks = null;
            if (payload.guardRisks != null) {
                risks = new ArrayList<>();
                for (ReportPayload.GuardRisk source : payload.guardRisks) {
                    if (source == null) {
                        risks.add(new GuardRisk());
                    } else {
                        risks.add(new GuardRisk(source.kind, source.allowedDir, source.exposed, source.unit));
                    }
                }
            }
            // nil 与空切片必须分开：null 表示旧 Agent 未上报该字段
            securityStore.saveGuardRisks(payload.node, risks, payload.guardRisks != null);

            if (payload.defenseStatus != null) {
                securityStore.saveDefenseStatus(payload.node, convertDefenseStatus(payload.defenseStatus));
            }
        }
        if (defenseStore != null) {
            if (payload.capabilities != null) {
                defenseStore.saveCap(payload.node, payload.capabilities.defense);
            }
            if (payload.defenseResult != null && payload.defenseResult.commandId != null
                    && !payload.defenseResult.commandId.isBlank()) {
                DefenseCommandResult res = new DefenseCommandResult();
                res.commandId = payload.defenseResult.commandId;
                res.state = payload.defenseResult.state == null ? "" : payload.defenseResult.state;
                res.message = payload.defenseResult.message;
                res.updatedAt = payload.defenseResult.updatedAt;
                defenseStore.updateResult(res);
            }
            defenseStore.expireOverdue();
        }
    }

    /** 把上报的安全事件转为服务端实体，节点/IP 缺失时回退到上报报文的值。 */
    private static SecurityEvent convertEvent(ReportPayload.SecurityEvent src, ReportPayload payload) {
        SecurityEvent e = new SecurityEvent();
        e.id = src.id == null ? "" : src.id;
        String node = src.node == null || src.node.isBlank() ? payload.node : src.node;
        e.node = node == null ? "" : node;
        String nodeIp = src.nodeIp == null || src.nodeIp.isBlank() ? payload.ip : src.nodeIp;
        e.nodeIp = nodeIp == null || nodeIp.isBlank() ? null : nodeIp;
        e.category = src.category == null ? "" : src.category;
        e.severity = src.severity == null ? "" : src.severity;
        e.message = src.message == null ? "" : src.message;
        e.detail = src.detail == null ? null : new LinkedHashMap<>(src.detail);
        e.sourceIp = src.sourceIp;
        e.sourceLocation = src.sourceLocation;
        e.user = src.user;
        e.timestamp = src.timestamp;
        if (src.banInfo != null) {
            SecurityEvent.BanInfo b = new SecurityEvent.BanInfo();
            b.action = src.banInfo.action == null ? "" : src.banInfo.action;
            b.ip = src.banInfo.ip == null ? "" : src.banInfo.ip;
            b.jail = src.banInfo.jail == null ? "" : src.banInfo.jail;
            b.failures = src.banInfo.failures;
            b.reason = src.banInfo.reason;
            e.banInfo = b;
        }
        return e;
    }

    /** 把上报的安全基线转为服务端实体，跳过 null 检查项。 */
    private static SecurityBaseline convertBaseline(ReportPayload.SecurityBaseline src, ReportPayload payload) {
        SecurityBaseline b = new SecurityBaseline();
        String node = src.node == null || src.node.isBlank() ? payload.node : src.node;
        b.node = node == null ? "" : node;
        String nodeIp = src.nodeIp == null || src.nodeIp.isBlank() ? payload.ip : src.nodeIp;
        b.nodeIp = nodeIp == null || nodeIp.isBlank() ? null : nodeIp;
        b.displayName = src.displayName;
        b.score = src.score;
        b.checkedAt = src.checkedAt;
        if (src.items != null) {
            b.items = new ArrayList<>(src.items.size());
            for (ReportPayload.SecurityBaselineItem item : src.items) {
                if (item == null) {
                    continue;
                }
                SecurityBaselineItem it = new SecurityBaselineItem();
                it.key = item.key == null ? "" : item.key;
                it.name = item.name == null ? "" : item.name;
                it.pass = item.pass;
                it.severity = item.severity == null ? "" : item.severity;
                it.weight = item.weight;
                it.score = item.score;
                it.detail = item.detail;
                b.items.add(it);
            }
        }
        return b;
    }

    /** 把上报的防护状态转为服务端实体。 */
    private static DefenseStatus convertDefenseStatus(ReportPayload.DefenseStatus src) {
        DefenseStatus st = new DefenseStatus();
        st.node = src.node == null ? "" : src.node;
        st.supported = src.supported;
        st.installed = src.installed;
        st.running = src.running;
        st.managedJail = src.managedJail;
        st.jails = src.jails;
        st.bannedIps = src.bannedIps;
        st.firewallAction = src.firewallAction;
        st.firewallVerified = src.firewallVerified;
        st.message = src.message;
        st.updatedAt = src.updatedAt;
        return st;
    }
}
