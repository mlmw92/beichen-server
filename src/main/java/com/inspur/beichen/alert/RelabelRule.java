package com.inspur.beichen.alert;

import java.util.regex.Pattern;

/** 标签重写：rename / delete / replace / set；when 满足时才应用。 */
public class RelabelRule {

    /** 操作：重命名标签。 */
    public static final String OP_RENAME = "rename";
    /** 操作：删除标签。 */
    public static final String OP_DELETE = "delete";
    /** 操作：正则替换标签值。 */
    public static final String OP_REPLACE = "replace";
    /** 操作：设置标签值。 */
    public static final String OP_SET = "set";

    /** 操作类型。 */
    public String op;
    /** 源标签名。 */
    public String source;
    /** 目标标签名。 */
    public String target;
    /** 正则表达式。 */
    public String pattern;
    /** 替换文本。 */
    public String replace;
    /** 设置的值。 */
    public String value;
    /** 生效条件。 */
    public MatchSet when;

    /** 校验阶段编译，运行期复用。 */
    transient Pattern compiledPattern;

    /** 创建默认 RelabelRule 实例。 */
    public RelabelRule() {
    }

    /** 返回操作类型。 */
    public String getOp() {
        return op;
    }

    /** 返回源标签名。 */
    public String getSource() {
        return source;
    }

    /** 返回目标标签名。 */
    public String getTarget() {
        return target;
    }

    /** 返回正则表达式。 */
    public String getPattern() {
        return pattern;
    }

    /** 返回替换文本。 */
    public String getReplace() {
        return replace;
    }

    /** 返回设置值。 */
    public String getValue() {
        return value;
    }

    /** 返回生效条件。 */
    public MatchSet getWhen() {
        return when;
    }
}
