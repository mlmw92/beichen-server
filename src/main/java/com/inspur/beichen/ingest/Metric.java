package com.inspur.beichen.ingest;

import java.util.Map;

/** 单条时序指标样本，由 Agent 上报或服务端由实例快照派生。 */
public class Metric {
    /** 所属节点主机名。 */
    public String node;
    /** 指标名。 */
    public String name;
    /** 额外标签（如 instance、group、pid）。 */
    public Map<String, String> labels;
    /** 指标值。 */
    public double value;
    /** 毫秒时间戳。 */
    public long timestamp;
}
