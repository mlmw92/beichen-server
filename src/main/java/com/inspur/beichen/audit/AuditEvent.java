package com.inspur.beichen.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class AuditEvent {
    public Instant time;
    public String user = "";
    public String method = "";
    public String path = "";
    public int status;
    public String remoteIP = "";
    public String sourceLocation;
    public boolean succeeded;
    public String requestId;
    public String category;
    public String action;
    public String detail;
    public long seq;
    public String prevHash;
    public String hash;
    public String keyFp;
}
