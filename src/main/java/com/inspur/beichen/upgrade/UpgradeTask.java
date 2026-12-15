package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/** 已上传待应用（或已应用）的升级任务。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeTask {

    public String id;
    public String version;
    public String notes;
    public String previousVersionMin;
    public long uploadedAt;
    /** pending | applying | applied | failed（成功应用后为 success，与 Go 版 result 一致）。 */
    public String status;
    public List<UpgradeComponent> components = new ArrayList<>();
    public String serverArch;
    public long serverSize;
    public long webSize;
    public List<String> agentArches = new ArrayList<>();
    public String error;

    public UpgradeTask copy() {
        UpgradeTask t = new UpgradeTask();
        t.id = id;
        t.version = version;
        t.notes = notes;
        t.previousVersionMin = previousVersionMin;
        t.uploadedAt = uploadedAt;
        t.status = status;
        if (components != null) {
            for (UpgradeComponent c : components) {
                t.components.add(c.copy());
            }
        }
        t.serverArch = serverArch;
        t.serverSize = serverSize;
        t.webSize = webSize;
        if (agentArches != null) {
            t.agentArches = new ArrayList<>(agentArches);
        }
        t.error = error;
        return t;
    }
}
