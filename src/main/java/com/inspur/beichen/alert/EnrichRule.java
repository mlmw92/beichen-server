package com.inspur.beichen.alert;

/** 标签注入：等价于带条件的 set，单独建模便于前端按「标签增补」编辑。 */
public class EnrichRule {

    /** 注入的标签名。 */
    public String target;
    /** 注入的标签值。 */
    public String value;
    /** 生效条件（满足时注入）。 */
    public MatchSet when;

    /** 创建默认 EnrichRule 实例。 */
    public EnrichRule() {
    }

    /** 返回目标标签名。 */
    public String getTarget() {
        return target;
    }

    /** 返回目标标签值。 */
    public String getValue() {
        return value;
    }

    /** 返回生效条件。 */
    public MatchSet getWhen() {
        return when;
    }
}
