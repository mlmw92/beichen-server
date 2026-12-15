package com.inspur.beichen.dial;

/**
 * 单次拨测结果，字段与 Go 版 {@code dialtest.Result} 一一对应。
 *
 * @param taskId      任务 ID
 * @param up          本次探测是否成功
 * @param latency     延迟（毫秒，保留两位小数）
 * @param certExpiry  证书剩余天数
 * @param certNotAfter 证书过期时间戳（毫秒）
 * @param statusCode  HTTP 状态码
 * @param error       失败原因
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

    /** 构造失败结果（延迟保留两位小数）。 */
    public static DialResult down(String taskId, double latency, String error) {
        return new DialResult(taskId, false, round2(latency), 0, 0, 0, error);
    }

    /** 构造成功结果。 */
    public static DialResult up(String taskId, double latency) {
        return new DialResult(taskId, true, round2(latency), 0, 0, 0, "");
    }

    /** 延迟四舍五入到两位小数。 */
    public static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
