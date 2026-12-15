package com.inspur.beichen.upgrade;

/** 升级流程中可直接展示给用户的错误；失败任务会随异常一起带回。 */
public class UpgradeException extends RuntimeException {

    /** 与错误关联的升级任务（无任务时为 null）；控制器失败响应据此返回 {@code {task,error}}。 */
    public final UpgradeTask task;

    /** 仅带错误信息的异常。 */
    public UpgradeException(String message) {
        this(message, null, null);
    }

    /** 带底层原因的异常。 */
    public UpgradeException(String message, Throwable cause) {
        this(message, null, cause);
    }

    /** 带失败任务快照的异常，供接口把失败状态一并返回前端。 */
    public UpgradeException(String message, UpgradeTask task) {
        this(message, task, null);
    }

    /** 构造异常，携带String、UpgradeTask、Throwable。 */
    private UpgradeException(String message, UpgradeTask task, Throwable cause) {
        super(message, cause);
        this.task = task;
    }
}
