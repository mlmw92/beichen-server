package com.inspur.beichen.asset;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class Asset {
    public long id;
    public String typeKey;
    public String naturalKey;
    public String name;
    public String node;
    public long createdAt;
    public long updatedAt;
    public Map<String, String> attrs = new LinkedHashMap<>();
    public boolean ignored;
    public String ignoreReason;
    public Long lastSeenAt;
}
