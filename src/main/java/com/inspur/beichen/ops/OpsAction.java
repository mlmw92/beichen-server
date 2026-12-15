package com.inspur.beichen.ops;

import java.util.List;

/** 运维动作目录项：动作类型、标题、分组、说明、是否只读及参数规格。 */
public record OpsAction(String kind, String title, String group, String desc,
                        boolean readOnly, List<Param> params) {

    /** 动作参数规格。 */
    public record Param(String name, String title, boolean required,
                        String pattern, String example, String desc) {
    }
}
