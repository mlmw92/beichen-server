package com.inspur.beichen.ops;

/** 运维任务状态常量与终态判断。 */
public final class OpsState {
    /** 已创建、等待 Agent 领取。 */
    public static final String QUEUED = "queued";
    /** 已被 Agent 领取并下发。 */
    public static final String DELIVERED = "delivered";
    /** Agent 执行中。 */
    public static final String RUNNING = "running";
    /** 执行成功。 */
    public static final String SUCCEEDED = "succeeded";
    /** 执行失败。 */
    public static final String FAILED = "failed";
    /** 超时未领取或未完成。 */
    public static final String EXPIRED = "expired";
    /** 被操作者取消。 */
    public static final String CANCELLED = "cancelled";

    /** 工具类，禁止实例化。 */
    private OpsState() {
    }

    /** 是否为终态（成功/失败/过期/取消）。 */
    public static boolean terminal(String state) {
        return SUCCEEDED.equals(state) || FAILED.equals(state) || EXPIRED.equals(state) || CANCELLED.equals(state);
    }
}
