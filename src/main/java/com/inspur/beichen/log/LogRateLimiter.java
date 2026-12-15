package com.inspur.beichen.log;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 日志上传按节点限流：令牌桶容量与速率均为 rateBps（字节/秒），超出返回 false 由调用方回 429。
 */
@Component
public class LogRateLimiter {

    /** 单节点令牌桶状态。 */
    private static final class Bucket {
        /** 当前可用令牌数（字节）。 */
        double tokens;
        /** 上次补充令牌的时间（毫秒）。 */
        long lastMs;
    }

    /** 节点名 -> 令牌桶。 */
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    /** 判断本次 bytes 字节的上传是否放行；rateBps <= 0 表示不限流。 */
    public boolean allow(String node, long bytes, long rateBps) {
        if (rateBps <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        Bucket b = buckets.computeIfAbsent(node == null ? "" : node, k -> {
            Bucket nb = new Bucket();
            nb.tokens = rateBps;
            nb.lastMs = now;
            return nb;
        });
        synchronized (b) {
            long elapsed = Math.max(0, now - b.lastMs);
            b.tokens = Math.min(rateBps, b.tokens + elapsed * (rateBps / 1000.0));
            b.lastMs = now;
            if (b.tokens < bytes) {
                return false;
            }
            b.tokens -= bytes;
            return true;
        }
    }
}
