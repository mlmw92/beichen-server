package com.inspur.beichen.upgrade;

/** 升级流程中可直接展示给用户的错误；失败任务会随异常一起带回。 */
public class UpgradeException extends RuntimeException {

    /** 与错误关联的升级任务（无任务时为 null）。 */
    public final UpgradeTask task;

    public UpgradeException(String message) {
        this(message, null, null);
    }

    public UpgradeException(String message, Throwable cause) {
        this(message, null, cause);
    }

    public UpgradeException(String message, UpgradeTask task) {
        this(message, task, null);
    }

    private UpgradeException(String message, UpgradeTask task, Throwable cause) {
        super(message, cause);
        this.task = task;
    }
}
