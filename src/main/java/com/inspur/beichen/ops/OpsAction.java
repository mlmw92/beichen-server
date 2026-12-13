package com.inspur.beichen.ops;

import java.util.List;

public record OpsAction(String kind, String title, String group, String desc,
                        boolean readOnly, List<Param> params) {

    public record Param(String name, String title, boolean required,
                        String pattern, String example, String desc) {
    }
}
