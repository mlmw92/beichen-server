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

    /** 安全存储。 */
    private final SecurityStore store;

    /** 创建 SecurityFlusher 实例，接收SecurityStore。 */
    public SecurityFlusher(SecurityStore store) {
        this.store = store;
    }

    /** 定时（每 10 秒）将安全存储的脏数据落盘。 */
    @Scheduled(fixedDelay = 10_000, initialDelay = 10_000)
    public void flush() {
        store.flush();
    }

    /** 应用关闭前补一次落盘，避免丢失最后一批变更。 */
    @PreDestroy
    public void flushOnShutdown() {
        store.flush();
    }
}
