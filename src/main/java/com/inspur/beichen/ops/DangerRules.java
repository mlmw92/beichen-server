package com.inspur.beichen.ops;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 高危参数判定：危险不等于禁止。
 *
 * <p>平台不提供任意命令执行，目标机器是否放行由它自己的 guards.ops 决定。因此这里的判定
 * 不是授权，而是代价：</p>
 * <ul>
 *   <li>审批开启时：命中的动作无条件进审批（不看它是否在审批范围清单里）；</li>
 *   <li>审批关闭时：不硬拦，由界面强提示 + 审计留痕承担代价。</li>
 * </ul>
 *
 * <p>规则清单只有一份（与 Go 版 model/danger.go 对齐），由 {@code /api/v1/ops/actions}
 * 下发给界面，界面与服务端用同一份名单，避免「界面没提醒、服务端却拦了」。</p>
 */
public final class DangerRules {

    /** 「系统自己会执行其内容」的目录：按路径前缀匹配。 */
    public static final List<String> PERSISTENCE_DIRS = List.of(
            "/etc/systemd/system", "/usr/lib/systemd/system", "/lib/systemd/system",
            "/etc/init.d", "/etc/cron.d", "/etc/cron.hourly", "/etc/cron.daily",
            "/etc/cron.weekly", "/etc/cron.monthly", "/var/spool/cron",
            "/etc/profile.d", "/etc/ld.so.conf.d", "/etc/sudoers.d",
            "/root/.ssh");

    /** 精确命中即为危险的账户与凭据文件。 */
    public static final List<String> SENSITIVE_FILES = List.of(
            "/etc/passwd",
            "/etc/shadow",
            "/etc/group",
            "/etc/sudoers",
            "/etc/ssh/sshd_config",
            "/root/.ssh/authorized_keys",
            "/root/.ssh/config",
            "/etc/pam.d/sshd");

    /** 精确命中即为危险的 systemd 单元：重启它们可能让机器失联或让平台掉线。 */
    public static final List<String> CRITICAL_UNITS = List.of(
            "sshd.service", "ssh.service",
            "systemd-logind.service", "dbus.service",
            "systemd-networkd.service", "NetworkManager.service", "networking.service",
            "firewalld.service", "ufw.service", "iptables.service",
            "docker.service", "containerd.service", "kubelet.service",
            "cron.service", "crond.service", "rsyslog.service", "systemd-journald.service",
            "monitor-agent.service");

    /** 一条命中的危险判定。 */
    public record Finding(String rule, String param, String value, String reason) {
    }

    /** 一条规则对外的形态（下发给界面在提交前提示）。 */
    public record Rule(String rule, String kind, String param, List<String> values,
                       boolean exact, String reason) {
    }

    /** 内部规则定义（对外通过 {@link Rule} 暴露）。 */
    private record RuleDef(String rule, String kind, String param, List<String> values,
                           boolean exact, String reason) {
    }

    /** 全部危险规则定义。 */
    private static final List<RuleDef> RULES = List.of(
            new RuleDef("push-persistence-dir", "file.push", "path", PERSISTENCE_DIRS, false,
                    "该目录里的文件会被系统自己执行：写进去即持久化，**不需要重启任何服务**"),
            new RuleDef("push-sensitive-file", "file.push", "path", SENSITIVE_FILES, true,
                    "覆盖它会直接改变谁能登进这台机器（账户或凭据文件）"),
            new RuleDef("restart-critical-unit", OpsCatalog.SVC_RESTART, "unit", CRITICAL_UNITS, true,
                    "重启它可能让这台机器失联，或者让平台自己掉线"));

    /** 工具类，禁止实例化。 */
    private DangerRules() {
    }

    /** 判定一次参数化动作是否命中危险参数，返回全部命中的规则。 */
    public static List<Finding> findings(String kind, Map<String, String> params) {
        List<Finding> out = new ArrayList<>();
        if (kind == null || params == null || params.isEmpty()) {
            return out;
        }
        for (RuleDef r : RULES) {
            if (!r.kind().equals(kind)) {
                continue;
            }
            String raw = params.get(r.param());
            String v = raw == null ? "" : raw.strip();
            if (v.isEmpty()) {
                continue;
            }
            for (String want : r.values()) {
                boolean hit = v.equals(want);
                if (!hit && !r.exact()) {
                    String dir = want.endsWith("/") ? want.substring(0, want.length() - 1) : want;
                    hit = v.startsWith(dir + "/");
                }
                if (hit) {
                    out.add(new Finding(r.rule(), r.param(), v, r.reason()));
                    break;
                }
            }
        }
        return out;
    }

    /** 全部规则对外的形态（供界面在提交前提示）。 */
    public static List<Rule> rules() {
        List<Rule> out = new ArrayList<>(RULES.size());
        for (RuleDef r : RULES) {
            out.add(new Rule(r.rule(), r.kind(), r.param(), r.values(), r.exact(), r.reason()));
        }
        return out;
    }
}
