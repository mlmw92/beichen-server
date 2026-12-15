package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 升级历史记录。
 *
 * <p>每次应用或回退都会追加一条并持久化到 {@code history.json}，接口按时间倒序返回。</p>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeHistoryEntry {

    /** 关联的升级任务号（回退任务以 rb- 开头）。 */
    public String id;
    /** 目标版本号。 */
    public String version;
    /** 动作：apply | rollback_to | upload_failed（当前仅写入前两种）。 */
    public String action;
    /** 记录时间（毫秒时间戳）。 */
    public long at;
    /** 操作者（接口参数 operator 或审批申请人）。 */
    public String operator;
    /** 结果：success | failed。 */
    public String result;
    /** 失败原因或附加说明；多个错误以分号连接。 */
    public String detail;
    /** 是否更新了 CDN 中的 agent 或安装脚本；未更新时为 null 且不序列化。 */
    public Boolean agentCDNUpdated;
}
