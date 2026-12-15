package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/** 单项基线检查结果。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityBaselineItem {
    /** 检查项 key。 */
    public String key = "";
    /** 检查项名称。 */
    public String name = "";
    /** 是否通过。 */
    public boolean pass;
    /** 严重级别。 */
    public String severity = "";
    /** 权重。 */
    public double weight;
    /** 得分。 */
    public double score;
    /** 检查详情。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String detail;

    /** 深拷贝检查项。 */
    public SecurityBaselineItem copy() {
        SecurityBaselineItem c = new SecurityBaselineItem();
        c.key = key;
        c.name = name;
        c.pass = pass;
        c.severity = severity;
        c.weight = weight;
        c.score = score;
        c.detail = detail;
        return c;
    }
}
