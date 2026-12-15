package com.inspur.beichen.asset;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/** 资产（配置项）记录：主机或中间件实例及其属性、忽略标记与最近上报时间。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Asset {
    /** 资产 ID。 */
    public long id;
    /** 类型 key（host / middleware-instance）。 */
    public String typeKey;
    /** 自然键（主机名，或 <类型>:<地址>）。 */
    public String naturalKey;
    /** 显示名。 */
    public String name;
    /** 所属节点主机名。 */
    public String node;
    /** 创建时间。 */
    public long createdAt;
    /** 更新时间。 */
    public long updatedAt;
    /** 资产属性键值（含人工与采集来源）。 */
    public Map<String, String> attrs = new LinkedHashMap<>();
    /** 是否已被忽略（隐藏）。 */
    public boolean ignored;
    /** 忽略原因。 */
    public String ignoreReason;
    /** 最近一次采集发现时间。 */
    public Long lastSeenAt;
}
