package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 已归档（已上传）升级包的记录，用于选择回退到指定版本。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeArchiveEntry {

    public String id;
    public String version;
    public long uploadedAt;
    public long size;
    public String notes;
}
