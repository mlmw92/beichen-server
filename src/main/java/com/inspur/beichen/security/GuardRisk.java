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
    public static final String EXEC = "exec";
    public static final String PERSISTENCE = "persistence";

    public String kind = "";
    public String allowedDir = "";
    public String exposed = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String unit = "";

    public GuardRisk() {
    }

    public GuardRisk(String kind, String allowedDir, String exposed, String unit) {
        this.kind = kind == null ? "" : kind;
        this.allowedDir = allowedDir == null ? "" : allowedDir;
        this.exposed = exposed == null ? "" : exposed;
        this.unit = unit == null ? "" : unit;
    }

    public GuardRisk normalized() {
        return new GuardRisk(kind, allowedDir, exposed, unit);
    }

    public String describe() {
        if (EXEC.equals(kind)) {
            return "护栏组合风险：允许写入的目录「" + allowedDir + "」覆盖了可重启单元「" + unit
                    + "」的可执行文件「" + exposed + "」——推一个文件再重启该服务，等于任意代码执行";
        }
        return "护栏组合风险：允许写入的目录「" + allowedDir + "」覆盖了系统会自动执行的目录「" + exposed
                + "」——写入即持久化，不需要重启任何服务";
    }

    public String summary() {
        return kind + "|" + allowedDir + "|" + exposed + "|" + unit;
    }
}
