package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/** 单项基线检查结果。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityBaselineItem {
    public String key = "";
    public String name = "";
    public boolean pass;
    public String severity = "";
    public double weight;
    public double score;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String detail;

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
