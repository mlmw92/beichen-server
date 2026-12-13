package com.inspur.beichen.ingest;

import com.inspur.beichen.alert.SecurityEventQueue;
import com.inspur.beichen.asset.AssetDiscovery;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.ops.OpsService;
import com.inspur.beichen.ops.OpsStore;
import com.inspur.beichen.ops.OpsTask;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class IngestController {

    private final AgentAuth agentAuth;
    private final NodeRegistry nodes;
    private final MetricEnricher enricher;
    private final RemoteWriteClient remoteWrite;
    private OpsService ops;
    private AssetDiscovery assetDiscovery;
    private SecurityEventQueue securityEvents;

    public IngestController(AgentAuth agentAuth, NodeRegistry nodes,
                            MetricEnricher enricher, RemoteWriteClient remoteWrite) {
        this.agentAuth = agentAuth;
        this.nodes = nodes;
        this.enricher = enricher;
        this.remoteWrite = remoteWrite;
    }

    @Autowired(required = false)
    public void setOps(OpsService ops) {
        this.ops = ops;
    }

    @Autowired(required = false)
    public void setAssetDiscovery(AssetDiscovery assetDiscovery) {
        this.assetDiscovery = assetDiscovery;
    }

    @Autowired(required = false)
    public void setSecurityEvents(SecurityEventQueue securityEvents) {
        this.securityEvents = securityEvents;
    }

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
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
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
                body.put("ops", command);
            }
        }
        return ResponseEntity.ok(body);
    }
}
