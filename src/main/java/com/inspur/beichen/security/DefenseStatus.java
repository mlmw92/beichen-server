package com.inspur.beichen.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/** 节点受控 fail2ban 防护状态。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefenseStatus {
    /** 节点名。 */
    public String node = "";
    /** Agent 是否支持防护指令。 */
    public boolean supported;
    /** fail2ban 是否已安装。 */
    public boolean installed;
    /** 防护服务是否运行中。 */
    public boolean running;
    /** 是否使用平台托管 jail。 */
    public boolean managedJail;
    /** jail 列表。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> jails;
    /** 当前封禁 IP 列表。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> bannedIps;
    /** 防火墙联动动作。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String firewallAction;
    /** 防火墙是否校验通过。 */
    public boolean firewallVerified;
    /** 状态说明。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public String message;
    /** 更新时间。 */
    public long updatedAt;

    /** 深拷贝状态。 */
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
