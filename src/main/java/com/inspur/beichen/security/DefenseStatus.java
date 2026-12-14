package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/** 节点受控 fail2ban 防护状态。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseStatus {
    public String node = "";
    public boolean supported;
    public boolean installed;
    public boolean running;
    public boolean managedJail;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> jails;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> bannedIps;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String firewallAction;
    public boolean firewallVerified;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    public long updatedAt;

    public DefenseStatus copy() {
        DefenseStatus c = new DefenseStatus();
        c.node = node;
        c.supported = supported;
        c.installed = installed;
        c.running = running;
        c.managedJail = managedJail;
        c.jails = jails == null ? null : List.copyOf(jails);
        c.bannedIps = bannedIps == null ? null : List.copyOf(bannedIps);
        c.firewallAction = firewallAction;
        c.firewallVerified = firewallVerified;
        c.message = message;
        c.updatedAt = updatedAt;
        return c;
    }

    /** 比较除采集时间外的全部字段。 */
    boolean sameContent(DefenseStatus other) {
        if (other == null) {
            return false;
        }
        return supported == other.supported
                && installed == other.installed
                && running == other.running
                && managedJail == other.managedJail
                && firewallVerified == other.firewallVerified
                && Objects.equals(node, other.node)
                && Objects.equals(jails, other.jails)
                && Objects.equals(bannedIps, other.bannedIps)
                && Objects.equals(firewallAction, other.firewallAction)
                && Objects.equals(message, other.message);
    }
}
