package com.inspur.beichen.security;

import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 安全存储合并落盘调度：每 10 秒 Flush 一次待写入变更，停机时再补一次，
 * 与 Go 版 RunFlusher(10s) 的行为一致。
 */
@Component
public class SecurityFlusher {

    private final SecurityStore store;

    public SecurityFlusher(SecurityStore store) {
        this.store = store;
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 10_000)
    public void flush() {
        store.flush();
    }

    @PreDestroy
    public void flushOnShutdown() {
        store.flush();
    }
}
