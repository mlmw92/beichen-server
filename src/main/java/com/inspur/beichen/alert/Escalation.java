package com.inspur.beichen.alert;

import java.util.List;

/**
 * 告警升级策略：持续未恢复超过 afterMinutes 后按升级级别/渠道通知，
 * 并按 repeatMinutes 间隔重复提醒（仅通知，不落新事件）。
 */
public record Escalation(boolean enabled, int afterMinutes, String toSeverity, int repeatMinutes,
                         List<String> channels) {
}
