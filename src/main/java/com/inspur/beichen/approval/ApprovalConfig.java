package com.inspur.beichen.approval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批开关与受管入口。默认关闭，范围预填五个入口，打开开关即生效。
 *
 * <p>判定按「入口」而不是权限点：同一个 {@code ops:exec} 既覆盖只读查询也覆盖写操作，
 * 按权限点开关会把排障查询也拦下来，反而促使人绕开审批。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ApprovalConfig {

    public static final String ENTRY_OPS_WRITE = "ops:write";
    public static final String ENTRY_DEFENSE = "defense";
    public static final String ENTRY_SYSTEM_UPGRADE = "system:upgrade";
    public static final String ENTRY_AGENT_UPGRADE = "agent:upgrade";
    public static final String ENTRY_DOCKER_WRITE = "docker:write";

    public static final int DEFAULT_TTL_MINUTES = 30;
    public static final int MIN_TTL_MINUTES = 1;
    public static final int MAX_TTL_MINUTES = 1440;
    public static final int DEFAULT_MAX_REQUESTS = 500;
    public static final int MIN_MAX_REQUESTS = 10;
    public static final int MAX_MAX_REQUESTS = 5000;

    private static final Map<String, String> ENTRY_LABELS = Map.of(
            ENTRY_OPS_WRITE, "写类操作动作（重启服务、文件分发等）",
            ENTRY_DEFENSE, "入侵防御处置下发（封禁/解封）",
            ENTRY_SYSTEM_UPGRADE, "Server 自身升级与回滚",
            ENTRY_AGENT_UPGRADE, "Agent 升级下发",
            ENTRY_DOCKER_WRITE, "Docker 写操作（启停 / 重启 / 删除容器、删除镜像）");

    public boolean enabled;
    public List<String> requireFor = new ArrayList<>();
    public int ttlMinutes = DEFAULT_TTL_MINUTES;
    public int maxRequests = DEFAULT_MAX_REQUESTS;

    public static ApprovalConfig defaultConfig() {
        ApprovalConfig c = new ApprovalConfig();
        c.enabled = false;
        c.requireFor = new ArrayList<>(knownEntries());
        c.ttlMinutes = DEFAULT_TTL_MINUTES;
        c.maxRequests = DEFAULT_MAX_REQUESTS;
        return c;
    }

    /** 去空白、去重、排序，并把数值夹进边界；0/负数会退化成危险取值，必须夹掉。 */
    public void normalize() {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        if (requireFor != null) {
            for (String raw : requireFor) {
                if (raw == null) {
                    continue;
                }
                String e = raw.strip();
                if (e.isEmpty() || !seen.add(e)) {
                    continue;
                }
                out.add(e);
            }
        }
        out.sort(String::compareTo);
        requireFor = out;
        if (ttlMinutes < MIN_TTL_MINUTES) {
            ttlMinutes = MIN_TTL_MINUTES;
        }
        if (ttlMinutes > MAX_TTL_MINUTES) {
            ttlMinutes = MAX_TTL_MINUTES;
        }
        if (maxRequests < MIN_MAX_REQUESTS) {
            maxRequests = MIN_MAX_REQUESTS;
        }
        if (maxRequests > MAX_MAX_REQUESTS) {
            maxRequests = MAX_MAX_REQUESTS;
        }
    }

    public long ttlMillis() {
        int minutes = ttlMinutes <= 0 ? DEFAULT_TTL_MINUTES : ttlMinutes;
        return minutes * 60_000L;
    }

    public boolean requiresApproval(String kind, boolean readOnly) {
        if (!enabled) {
            return false;
        }
        for (String e : requireFor) {
            if (ENTRY_OPS_WRITE.equals(e) && !readOnly) {
                return true;
            }
            if (("ops:" + kind).equals(e)) {
                return true;
            }
            if (e.equals(kind)) {
                return true;
            }
        }
        return false;
    }

    /** 批准该动作还需要它本身的哪个权限点；空串表示只查 approval:approve。 */
    public static String underlyingPerm(String entry) {
        if (entry == null) {
            return "";
        }
        return switch (entry) {
            case ENTRY_DEFENSE -> "security:write";
            case ENTRY_SYSTEM_UPGRADE -> "system:upgrade";
            case ENTRY_AGENT_UPGRADE -> "agent:upgrade";
            case ENTRY_DOCKER_WRITE -> "docker:write";
            default -> entry.equals(ENTRY_OPS_WRITE) || entry.startsWith("ops:") ? "ops:exec" : "";
        };
    }

    public static String entryLabel(String entry) {
        return ENTRY_LABELS.getOrDefault(entry, entry);
    }

    public static List<String> knownEntries() {
        return ENTRY_LABELS.keySet().stream().sorted().toList();
    }

    public ApprovalConfig copy() {
        ApprovalConfig c = new ApprovalConfig();
        c.enabled = enabled;
        c.requireFor = requireFor == null ? new ArrayList<>() : new ArrayList<>(requireFor);
        c.ttlMinutes = ttlMinutes;
        c.maxRequests = maxRequests;
        return c;
    }
}
