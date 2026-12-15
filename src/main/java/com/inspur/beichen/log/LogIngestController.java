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

/** Agent 日志上报入口：鉴权、来源校验、限流后写入 VictoriaLogs。 */
@RestController
public class LogIngestController {

    /** JSON 解析器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** Agent 鉴权。 */
    private final AgentAuth agentAuth;
    /** 日志后端客户端。 */
    private final VictoriaLogsClient logs;
    /** 节点注册表（校验来源声明）。 */
    private final NodeRegistry nodes;
    /** 上传限流器。 */
    private final LogRateLimiter limiter;
    /** 日志后端配置。 */
    private final LegacyConfig.LogVictoriaLogs cfg;

    /** 构造器，注入 Agent 鉴权、日志客户端、节点注册表、限流器与日志后端配置。 */
    public LogIngestController(AgentAuth agentAuth, VictoriaLogsClient logs,
                               NodeRegistry nodes, LogRateLimiter limiter, LegacyConfig cfg) {
        this.agentAuth = agentAuth;
        this.logs = logs;
        this.nodes = nodes;
        this.limiter = limiter;
        this.cfg = cfg.logVictoriaLogs();
    }

    /**
     * 接收一批日志：依次校验密钥、启用状态、请求体大小、JSON 格式、来源/容器身份、
     * 节点是否声明该来源与速率限制，最后写入日志后端并返回接收回执。
     */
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

    /** 校验节点是否声明了该日志来源；节点未上报来源清单时放行。 */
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

    /** 估算批次字节数（正文长度 + 每行固定开销 64 字节），用于限流。 */
    private static long estimateBytes(LogBatch b) {
        long n = 0;
        for (LogLine l : b.lines) {
            n += (l.text == null ? 0 : l.text.length()) + 64L;
        }
        return n;
    }
}
