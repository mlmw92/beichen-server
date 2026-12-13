package com.inspur.beichen.log;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.ingest.AgentAuth;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
public class LogIngestController {

    private static final ObjectMapper OM = new ObjectMapper();

    private final AgentAuth agentAuth;
    private final VictoriaLogsClient logs;
    private final NodeRegistry nodes;
    private final LogRateLimiter limiter;
    private final LegacyConfig.LogVictoriaLogs cfg;

    public LogIngestController(AgentAuth agentAuth, VictoriaLogsClient logs,
                               NodeRegistry nodes, LogRateLimiter limiter, LegacyConfig cfg) {
        this.agentAuth = agentAuth;
        this.logs = logs;
        this.nodes = nodes;
        this.limiter = limiter;
        this.cfg = cfg.logVictoriaLogs();
    }

    @PostMapping("/api/v1/logs")
    public ResponseEntity<?> ingest(@RequestHeader(value = "X-Agent-Secret", required = false) String secret,
                                    HttpServletRequest request) {
        if (!agentAuth.authorized(secret)) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        if (!logs.enabled()) {
            return ResponseEntity.status(503).body(Map.of("error", "central logs disabled"));
        }
        long maxBody = cfg.maxBodyBytes() > 0 ? cfg.maxBodyBytes() : 4L << 20;
        byte[] body;
        try {
            body = request.getInputStream().readNBytes((int) Math.min(maxBody + 1, Integer.MAX_VALUE));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad request"));
        }
        if (body.length > maxBody) {
            return ResponseEntity.status(413).body(Map.of("error", "request too large (limit " + maxBody + " bytes)"));
        }
        LogBatch batch;
        try {
            batch = OM.readValue(new String(body, StandardCharsets.UTF_8), LogBatch.class);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad request"));
        }
        if (!LogValidation.validSource(batch.source)) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid source name"));
        }
        if (LogValidation.invalidOrigin(batch.origin)) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid log origin"));
        }
        if (batch.lines != null) {
            for (LogLine line : batch.lines) {
                if (line == null) {
                    return ResponseEntity.badRequest().body(Map.of("error", "invalid log line"));
                }
            }
        }
        if (batch.lines == null || batch.lines.isEmpty()) {
            return ResponseEntity.ok(new LogHit.AppendResult());
        }
        if (!sourceDeclared(batch.node, batch.source)) {
            return ResponseEntity.status(403).body(Map.of("error", "source not declared by node"));
        }
        long bytes = estimateBytes(batch);
        if (!limiter.allow(batch.node, bytes, cfg.uploadRateBps())) {
            return ResponseEntity.status(429)
                    .header("Retry-After", "1")
                    .body(Map.of("error", "rate limited"));
        }
        try {
            return ResponseEntity.ok(logs.append(batch));
        } catch (VictoriaLogsClient.BackendUnavailableException e) {
            return ResponseEntity.status(502).body(Map.of("error", "store unavailable: " + e.getMessage()));
        } catch (VictoriaLogsClient.BadRequestException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "store failed: " + e.getMessage()));
        }
    }

    private boolean sourceDeclared(String node, String source) {
        if (node == null || node.isBlank()) {
            return true;
        }
        Node n = nodes.get(node).orElse(null);
        if (n == null || n.logSources == null || n.logSources.isEmpty()) {
            return true;
        }
        return n.logSources.contains(source);
    }

    private static long estimateBytes(LogBatch b) {
        long n = 0;
        for (LogLine l : b.lines) {
            n += (l.text == null ? 0 : l.text.length()) + 64L;
        }
        return n;
    }
}
