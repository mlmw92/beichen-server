package com.inspur.beichen.dial;

/**
 * 单次拨测结果，字段与 Go 版 {@code dialtest.Result} 一一对应。
 */
public record DialResult(
        String taskId,
        boolean up,
        double latency,
        double certExpiry,
        long certNotAfter,
        int statusCode,
        String error) {

    public DialResult {
        taskId = taskId == null ? "" : taskId;
        error = error == null ? "" : error;
    }

    public static DialResult down(String taskId, double latency, String error) {
        return new DialResult(taskId, false, round2(latency), 0, 0, 0, error);
    }

    public static DialResult up(String taskId, double latency) {
        return new DialResult(taskId, true, round2(latency), 0, 0, 0, "");
    }

    public static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
