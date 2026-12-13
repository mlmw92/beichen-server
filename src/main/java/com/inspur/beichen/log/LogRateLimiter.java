package com.inspur.beichen.log;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class LogRateLimiter {

    private static final class Bucket {
        double tokens;
        long lastMs;
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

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
