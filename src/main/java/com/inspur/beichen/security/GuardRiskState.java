package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/** 某节点的护栏风险状态。reported=false 表示从未上报过该字段（旧 Agent）。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class GuardRiskState {
    public String node = "";
    public List<GuardRisk> risks = new ArrayList<>();
    public boolean reported;
    public long reportedAt;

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
