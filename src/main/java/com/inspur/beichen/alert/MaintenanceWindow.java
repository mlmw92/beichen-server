package com.inspur.beichen.alert;

/**
 * 全局维护窗口：启用后，窗口内产生的告警仍记录，但不发送外部通知。
 *
 * @param enabled 是否启用
 * @param start   开始时间（毫秒）
 * @param end     结束时间（毫秒）
 * @param reason  维护原因
 */
public record MaintenanceWindow(boolean enabled, long start, long end, String reason) {
}
