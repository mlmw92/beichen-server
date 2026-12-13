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

    private static final Logger LOG = LoggerFactory.getLogger(AlertScheduler.class);

    private final ThresholdEvaluator evaluator;

    public AlertScheduler(ThresholdEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    public void tick() {
        try {
            evaluator.evaluateOnce();
        } catch (RuntimeException e) {
            LOG.warn("告警评估失败", e);
        }
    }
}
