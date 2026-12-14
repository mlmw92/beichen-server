package com.inspur.beichen.alert;

/** 标签注入：等价于带条件的 set，单独建模便于前端按「标签增补」编辑。 */
public class EnrichRule {

    public String target;
    public String value;
    public MatchSet when;

    public EnrichRule() {
    }

    public String getTarget() {
        return target;
    }

    public String getValue() {
        return value;
    }

    public MatchSet getWhen() {
        return when;
    }
}
