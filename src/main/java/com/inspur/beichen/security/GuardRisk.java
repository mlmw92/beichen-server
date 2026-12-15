package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 护栏组合风险：允许写入的目录覆盖了可重启单元的可执行文件，或覆盖了系统自动执行目录。
 *
 * <p>文案与去重摘要与 Go 版 {@code model.GuardRisk} 保持一致，便于两版混跑和界面统一展示。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class GuardRisk {
    /** 风险类型：允许目录覆盖了可重启单元的可执行文件。 */
    public static final String EXEC = "exec";
    /** 风险类型：允许目录覆盖了系统自动执行目录。 */
    public static final String PERSISTENCE = "persistence";

    /** 风险类型。 */
    public String kind = "";
    /** 允许写入的目录。 */
    public String allowedDir = "";
    /** 暴露的可执行文件或系统目录。 */
    public String exposed = "";
    /** 关联的 systemd 单元（exec 类型有值）。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String unit = "";

    /** 创建默认 GuardRisk 实例。 */
    public GuardRisk() {
    }

    /** 创建 GuardRisk 实例，接收String、String、String、String。 */
    public GuardRisk(String kind, String allowedDir, String exposed, String unit) {
        this.kind = kind == null ? "" : kind;
        this.allowedDir = allowedDir == null ? "" : allowedDir;
        this.exposed = exposed == null ? "" : exposed;
        this.unit = unit == null ? "" : unit;
    }

    /** 返回字段归一化后的副本（null 转空串）。 */
    public GuardRisk normalized() {
        return new GuardRisk(kind, allowedDir, exposed, unit);
    }

    /** 生成面向用户的中文风险描述。 */
    public String describe() {
        if (EXEC.equals(kind)) {
            return "护栏组合风险：允许写入的目录「" + allowedDir + "」覆盖了可重启单元「" + unit
                    + "」的可执行文件「" + exposed + "」——推一个文件再重启该服务，等于任意代码执行";
        }
        return "护栏组合风险：允许写入的目录「" + allowedDir + "」覆盖了系统会自动执行的目录「" + exposed
                + "」——写入即持久化，不需要重启任何服务";
    }

    /** 用于去重与事件 ID 的摘要键。 */
    public String summary() {
        return kind + "|" + allowedDir + "|" + exposed + "|" + unit;
    }
}
