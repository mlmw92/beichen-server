package com.inspur.beichen.node;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.inspur.beichen.ingest.HostInfo;

import java.util.List;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class Node {
    public String hostname;
    public String mode;
    public String displayName;
    public String ip;
    public String os;
    public String arch;
    public String group;
    public Map<String, String> labels;
    public String version;
    public HostInfo hostInfo;
    public String status;
    public long lastSeen;
    public long createdAt;
    public List<String> logSources;
}
