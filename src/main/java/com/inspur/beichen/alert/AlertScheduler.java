package com.inspur.beichen.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 告警评估调度：默认每 15 秒执行一轮，与 Go 版默认 evalInterval 一致。
 * 单轮异常只记录日志，不影响后续轮次。
 */
@Component
public class AlertScheduler {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(AlertScheduler.class);
    /** 告警评估周期（毫秒），与 Go 版默认 evalInterval 一致。 */
    public static final long INTERVAL_MS = 15_000L;

    /** 告警评估器。 */
    private final AlertEvaluator evaluator;

    /** 创建 AlertScheduler 实例，接收AlertEvaluator。 */
    public AlertScheduler(AlertEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    /** 定时执行一轮评估。 */
    @Scheduled(fixedDelay = INTERVAL_MS, initialDelay = INTERVAL_MS)
    public void tick() {
        try {
            evaluator.evaluateOnce();
        } catch (RuntimeException e) {
            LOG.warn("告警评估失败", e);
        }
    }
}
