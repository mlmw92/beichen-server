package com.inspur.beichen.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 高危命令的事后发现：从 sudo 审计事件的命令原文中匹配"必然危险"的形态，
 * 派生 {@code high_risk_cmd} 事件。规则与窗口与 Go 版保持一致。
 */
public final class HighRiskScanner {

    /** 高危命令事件去重时间窗口（10 分钟）。 */
    public static final long HIGH_RISK_WINDOW_MS = 10 * 60 * 1000L;
    /** 派生事件分类：高危命令。 */
    public static final String CATEGORY_HIGH_RISK_CMD = "high_risk_cmd";
    /** 输入事件分类：sudo 审计。 */
    public static final String CATEGORY_SUDO_AUDIT = "sudo_audit";

    /** 命中的规则与原因。 */
    public record Finding(String rule, String reason) {
    }

    /** 内置检测规则。 */
    private record Rule(String id, Pattern pattern, String reason) {
    }

    /** 命令名之前的边界，允许一个绝对路径前缀（真实 sudo 日志记的是完整路径）。 */
    private static final String CMD_PREFIX = "(^|[\\s;&|=])(/[^\\s;&|]*/)?";

    /** 全部高危命令规则。 */
    private static final List<Rule> RULES = List.of(
            rule("rm-rf-root",
                    CMD_PREFIX + "rm\\s+(-[a-zA-Z]+\\s+)*-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\\s+/(\\s|$|\\*)",
                    "递归强制删除根目录"),
            rule("rm-rf-root-flags-split",
                    CMD_PREFIX + "rm\\s+.*-[a-zA-Z]*r[a-zA-Z]*\\s+.*-[a-zA-Z]*f[a-zA-Z]*\\s+/(\\s|$|\\*)",
                    "递归强制删除根目录（参数分开写）"),
            rule("dd-of-device",
                    CMD_PREFIX + "dd\\b[^|;&]*\\bof=/dev/",
                    "直接向块设备写入（可能毁掉磁盘或分区表）"),
            rule("mkfs",
                    CMD_PREFIX + "mkfs(\\.[a-z0-9]+)?\\s",
                    "格式化文件系统"),
            rule("chmod-777-root",
                    CMD_PREFIX + "chmod\\b[^|;&]*\\s(-R\\s+)?0?777\\s+/(\\s|$)",
                    "把根目录权限改成所有人可写"),
            rule("chown-recursive-root",
                    CMD_PREFIX + "chown\\b[^|;&]*\\s-R\\b[^|;&]*\\s/(\\s|$)",
                    "递归改掉根目录的属主"),
            rule("pipe-download-to-shell",
                    CMD_PREFIX + "(curl|wget)\\b[^|]*\\|\\s*(sudo\\s+)?(/[^\\s;&|]*/)?(ba|z|da)?sh\\b",
                    "把下载来的内容直接交给 shell 执行（内容不可审计）"),
            rule("overwrite-account-file",
                    ">>?\\s*/etc/(passwd|shadow|sudoers|gshadow)\\b",
                    "重定向覆盖账户或 sudo 配置"),
            rule("flush-firewall",
                    CMD_PREFIX + "iptables\\s+-F\\b|" + CMD_PREFIX + "nft\\s+flush\\s+ruleset\\b",
                    "清空防火墙规则（等于临时摘掉所有防护）"),
            rule("clear-history",
                    "(^|[\\s;&|])history\\s+-c\\b|>\\s*~?/?\\.bash_history\\b",
                    "清除命令历史（抹掉痕迹）"),
            rule("stop-remote-access",
                    CMD_PREFIX + "systemctl\\s+(stop|disable|mask)\\s+(sshd|ssh|monitor-agent)\\.service\\b",
                    "停掉远程登录或平台 Agent（断掉自己的后路）"),
            rule("kill-init",
                    CMD_PREFIX + "kill\\s+-9\\s+1(\\s|$)",
                    "杀死 PID 1（会拖垮整个系统）"),
            rule("account-change",
                    CMD_PREFIX + "(useradd|userdel|usermod|chpasswd|visudo)\\s|" + CMD_PREFIX + "passwd\\s+\\S+",
                    "新增/删除账户或改他人口令"));

    /** 编译并构造一条规则。 */
    private static Rule rule(String id, String regex, String reason) {
        return new Rule(id, Pattern.compile(regex), reason);
    }

    /** 工具类，禁止实例化。 */
    private HighRiskScanner() {
    }

    /** 扫描命令文本，返回所有命中规则（无命中或空命令返回空列表）。 */
    public static List<Finding> scanCommand(String cmd) {
        if (cmd == null) {
            return List.of();
        }
        String text = cmd.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        List<Finding> out = new ArrayList<>();
        for (Rule r : RULES) {
            if (r.pattern().matcher(text).find()) {
                out.add(new Finding(r.id(), r.reason()));
            }
        }
        return out;
    }

    /** 从一条 sudo 审计事件派生高危命令事件；非 sudo 或未命中返回空列表。 */
    public static List<SecurityEvent> deriveHighRisk(SecurityEvent e) {
        if (e == null || !CATEGORY_SUDO_AUDIT.equals(e.category)) {
            return List.of();
        }
        String cmd = e.detail == null ? "" : e.detail.get("command");
        cmd = cmd == null ? "" : cmd.strip();
        if (cmd.isEmpty()) {
            return List.of();
        }
        List<Finding> findings = scanCommand(cmd);
        if (findings.isEmpty()) {
            return List.of();
        }
        List<SecurityEvent> out = new ArrayList<>(findings.size());
        for (Finding f : findings) {
            SecurityEvent d = new SecurityEvent();
            d.id = highRiskEventId(e.node, f.rule(), cmd, e.timestamp);
            d.node = e.node;
            d.nodeIp = e.nodeIp;
            d.category = CATEGORY_HIGH_RISK_CMD;
            d.severity = "critical";
            d.message = "高危命令：" + f.reason();
            Map<String, String> detail = new LinkedHashMap<>();
            detail.put("rule", f.rule());
            detail.put("command", cmd);
            String targetUser = e.detail == null ? null : e.detail.get("targetUser");
            if (targetUser != null && !targetUser.isEmpty()) {
                detail.put("targetUser", targetUser);
            }
            d.detail = detail;
            d.sourceIp = e.sourceIp;
            d.user = e.user;
            d.timestamp = e.timestamp;
            out.add(d);
        }
        return out;
    }

    /** 生成高危命令事件 ID（节点 + 规则 + 命令摘要 + 10 分钟窗口）。 */
    static String highRiskEventId(String node, String rule, String cmd, long ts) {
        return (node == null ? "" : node) + "|" + CATEGORY_HIGH_RISK_CMD + "|" + rule + "|"
                + sha256Prefix8(cmd) + "|" + (ts / HIGH_RISK_WINDOW_MS);
    }

    /** 计算字符串 SHA-256 摘要的前 8 字节十六进制表示。 */
    static String sha256Prefix8(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            byte[] first = new byte[8];
            System.arraycopy(digest, 0, first, 0, 8);
            return HexFormat.of().formatHex(first);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
