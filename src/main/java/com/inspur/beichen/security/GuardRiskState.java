package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/** 某节点的护栏风险状态。reported=false 表示从未上报过该字段（旧 Agent）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class GuardRiskState {
    /** 节点名。 */
    public String node = "";
    /** 风险列表。 */
    public List<GuardRisk> risks = new ArrayList<>();
    /** Agent 是否上报了护栏风险字段。 */
    public boolean reported;
    /** 上报时间。 */
    public long reportedAt;

    /** 深拷贝状态（风险项归一化）。 */
    public GuardRiskState copy() {
        GuardRiskState c = new GuardRiskState();
        c.node = node;
        c.reported = reported;
        c.reportedAt = reportedAt;
        c.risks = new ArrayList<>();
        if (risks != null) {
            for (GuardRisk r : risks) {
                if (r != null) {
                    c.risks.add(r.normalized());
                }
            }
        }
        return c;
    }
}
