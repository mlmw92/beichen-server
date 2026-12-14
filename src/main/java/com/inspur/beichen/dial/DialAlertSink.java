package com.inspur.beichen.dial;

import java.util.List;

/**
 * 拨测状态变化告警回调：由告警模块实现，避免拨测包反向依赖告警包。
 */
public interface DialAlertSink {

    /** 拨测状态跃迁：up=false 触发故障，up=true 表示恢复。 */
    void emitDialAlert(DialTask task, DialResult result, boolean up);

    /** HTTPS 任务解析到对端证书时调用，用于证书过期预警。 */
    void emitCertAlert(DialTask task, DialResult result);

    /** 对账任务生命周期：清理已删除/停用/目标变更任务遗留的活跃告警。 */
    default void reconcileTasks(List<DialTask> tasks) {
    }

    /** 成功探测对账：幂等清理进程重启后残留的同任务 firing 告警。 */
    default void reconcileSuccess(DialTask task, DialResult result) {
    }
}
