package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 主机安全基线检查结果（0-100 评分与逐项明细）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityBaseline {
    public String node = "";
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String nodeIp;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String displayName;
    public double score;
    public List<SecurityBaselineItem> items = new ArrayList<>();
    public long checkedAt;

    public SecurityBaseline copy() {
        SecurityBaseline c = new SecurityBaseline();
        c.node = node;
        c.nodeIp = nodeIp;
        c.displayName = displayName;
        c.score = score;
        c.checkedAt = checkedAt;
        if (items != null) {
            c.items = new ArrayList<>(items.size());
            for (SecurityBaselineItem it : items) {
                if (it != null) {
                    c.items.add(it.copy());
                }
            }
        }
        return c;
    }
}
