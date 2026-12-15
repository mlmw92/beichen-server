package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 升级历史记录。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeHistoryEntry {

    public String id;
    public String version;
    /** apply | rollback_to | upload_failed */
    public String action;
    public long at;
    public String operator;
    /** success | failed */
    public String result;
    public String detail;
    public Boolean agentCDNUpdated;
}
