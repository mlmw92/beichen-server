package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 升级包内一个组件：server / agent / web / agent-script。 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeComponent {

    public String name;
    public String arch;
    public String source;
    public String target;
    public String action;
    public String mode;
    public String checksum;

    public UpgradeComponent copy() {
        UpgradeComponent c = new UpgradeComponent();
        c.name = name;
        c.arch = arch;
        c.source = source;
        c.target = target;
        c.action = action;
        c.mode = mode;
        c.checksum = checksum;
        return c;
    }
}
