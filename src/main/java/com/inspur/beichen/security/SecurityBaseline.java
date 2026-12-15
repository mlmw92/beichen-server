package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 主机安全基线检查结果（0-100 评分与逐项明细）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityBaseline {
    /** 节点名。 */
    public String node = "";
    /** 节点 IP（可由节点注册表补全）。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String nodeIp;
    /** 节点显示名。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String displayName;
    /** 综合评分（0-100）。 */
    public double score;
    /** 逐项检查结果。 */
    public List<SecurityBaselineItem> items = new ArrayList<>();
    /** 检查时间。 */
    public long checkedAt;

    /** 深拷贝基线结果。 */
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
