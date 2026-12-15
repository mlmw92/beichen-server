package com.inspur.beichen.alert;

import java.util.List;

/**
 * 告警升级策略：持续未恢复超过 afterMinutes 后按升级级别/渠道通知，
 * 并按 repeatMinutes 间隔重复提醒（仅通知，不落新事件）。
 *
 * @param enabled       是否启用升级
 * @param afterMinutes  触发升级的未恢复时长（分钟）
 * @param toSeverity    升级后的严重级别
 * @param repeatMinutes 重复提醒间隔（分钟）
 * @param channels      升级通知渠道
 */
public record Escalation(boolean enabled, int afterMinutes, String toSeverity, int repeatMinutes,
                         List<String> channels) {
}
