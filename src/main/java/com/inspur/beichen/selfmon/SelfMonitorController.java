package com.inspur.beichen.selfmon;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 系统自监控接口：返回 Server 当前运行指标快照，供前端「系统自监控」页与运维排查使用。 */
@RestController
public class SelfMonitorController {

    /** 自监控收集器。 */
    private final SelfMonitor monitor;

    /** 注入自监控收集器。 */
    public SelfMonitorController(SelfMonitor monitor) {
        this.monitor = monitor;
    }

    /** GET /api/v1/self/status：返回快照、节点标签、采集时间与指标前缀（需 dashboard:read 权限）。 */
    @GetMapping("/api/v1/self/status")
    @RequirePermission("dashboard:read")
    public Map<String, Object> status() {
        SelfMonitor.Snapshot snapshot = monitor.snapshot();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("metrics", snapshot);
        body.put("nodeLabel", snapshot.node);
        body.put("collectedAt", snapshot.collectedAt);
        body.put("metricPrefix", SelfMonitor.METRIC_PREFIX);
        return body;
    }
}
