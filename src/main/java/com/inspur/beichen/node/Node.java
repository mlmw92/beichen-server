package com.inspur.beichen.node;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.inspur.beichen.ingest.HostInfo;

import java.util.List;
import java.util.Map;

/** 节点实体：主机/代理信息、分组、标签、版本与在线状态。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Node {
    /** 节点主机名（唯一标识）。 */
    public String hostname;
    /** 节点模式：空/host 表示主机，edge/hub 为代理节点。 */
    public String mode;
    /** 显示名称。 */
    public String displayName;
    /** 节点 IP 地址。 */
    public String ip;
    /** 操作系统。 */
    public String os;
    /** CPU 架构（amd64/arm64/arm）。 */
    public String arch;
    /** 所属节点分组。 */
    public String group;
    /** 自定义标签。 */
    public Map<String, String> labels;
    /** Agent 版本。 */
    public String version;
    /** 主机基础信息（CPU/内存/磁盘等）。 */
    public HostInfo hostInfo;
    /** 在线状态：online/offline。 */
    public String status;
    /** 最近心跳时间（毫秒时间戳）。 */
    public long lastSeen;
    /** 首次注册时间（毫秒时间戳）。 */
    public long createdAt;
    /** 可采集的日志来源列表。 */
    public List<String> logSources;
}
