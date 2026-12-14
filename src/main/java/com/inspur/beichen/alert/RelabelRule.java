package com.inspur.beichen.alert;

import java.util.regex.Pattern;

/** 标签重写：rename / delete / replace / set；when 满足时才应用。 */
public class RelabelRule {

    public static final String OP_RENAME = "rename";
    public static final String OP_DELETE = "delete";
    public static final String OP_REPLACE = "replace";
    public static final String OP_SET = "set";

    public String op;
    public String source;
    public String target;
    public String pattern;
    public String replace;
    public String value;
    public MatchSet when;

    /** 校验阶段编译，运行期复用。 */
    transient Pattern compiledPattern;

    public RelabelRule() {
    }

    public String getOp() {
        return op;
    }

    public String getSource() {
        return source;
    }

    public String getTarget() {
        return target;
    }

    public String getPattern() {
        return pattern;
    }

    public String getReplace() {
        return replace;
    }

    public String getValue() {
        return value;
    }

    public MatchSet getWhen() {
        return when;
    }
}
