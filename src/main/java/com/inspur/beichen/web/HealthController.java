package com.inspur.beichen.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 健康检查接口：返回服务状态、版本与已运行秒数。 */
@RestController
public class HealthController {

    /** 服务启动时间，用于计算运行时长。 */
    private final Instant startedAt = Instant.now();

    /** GET /healthz：进程存活即返回 ok 及版本、运行时长。 */
    @GetMapping("/healthz")
    public Map<String, Object> healthz() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        // 版本号统一取 SystemController.VERSION，避免两处常量漂移
        body.put("version", SystemController.VERSION);
        body.put("uptimeSeconds", Duration.between(startedAt, Instant.now()).toSeconds());
        return body;
    }
}
