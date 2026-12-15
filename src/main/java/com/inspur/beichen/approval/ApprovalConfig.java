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

    /** 入口：写类运维动作。 */
    public static final String ENTRY_OPS_WRITE = "ops:write";
    /** 入口：入侵防御处置下发。 */
    public static final String ENTRY_DEFENSE = "defense";
    /** 入口：Server 自身升级与回滚。 */
    public static final String ENTRY_SYSTEM_UPGRADE = "system:upgrade";
    /** 入口：Agent 升级下发。 */
    public static final String ENTRY_AGENT_UPGRADE = "agent:upgrade";
    /** 入口：Docker 写操作。 */
    public static final String ENTRY_DOCKER_WRITE = "docker:write";

    /** 审批单默认有效期（分钟）。 */
    public static final int DEFAULT_TTL_MINUTES = 30;
    /** 有效期下限（分钟）。 */
    public static final int MIN_TTL_MINUTES = 1;
    /** 有效期上限（分钟）。 */
    public static final int MAX_TTL_MINUTES = 1440;
    /** 审批单默认保留上限。 */
    public static final int DEFAULT_MAX_REQUESTS = 500;
    /** 保留上限最小值。 */
    public static final int MIN_MAX_REQUESTS = 10;
    /** 保留上限最大值。 */
    public static final int MAX_MAX_REQUESTS = 5000;

    /** 入口 key -> 中文说明。 */
    private static final Map<String, String> ENTRY_LABELS = Map.of(
            ENTRY_OPS_WRITE, "写类操作动作（重启服务、文件分发等）",
            ENTRY_DEFENSE, "入侵防御处置下发（封禁/解封）",
            ENTRY_SYSTEM_UPGRADE, "Server 自身升级与回滚",
            ENTRY_AGENT_UPGRADE, "Agent 升级下发",
            ENTRY_DOCKER_WRITE, "Docker 写操作（启停 / 重启 / 删除容器、删除镜像）");

    /** 是否开启审批。 */
    public boolean enabled;
    /** 需要审批的入口列表（内置入口或 ops:<动作名>）。 */
    public List<String> requireFor = new ArrayList<>();
    /** 审批单有效期（分钟）。 */
    public int ttlMinutes = DEFAULT_TTL_MINUTES;
    /** 审批单保留上限。 */
    public int maxRequests = DEFAULT_MAX_REQUESTS;

    /** 默认配置：关闭审批，但预填全部内置入口，打开即生效。 */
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

    /** 有效期转为毫秒；非法值回退默认 30 分钟。 */
    public long ttlMillis() {
        int minutes = ttlMinutes <= 0 ? DEFAULT_TTL_MINUTES : ttlMinutes;
        return minutes * 60_000L;
    }

    /** 判断某入口（或 ops 动作名）是否需要审批；只读动作仅在明确匹配入口时命中。 */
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

    /** 入口中文名，未知入口原样返回。 */
    public static String entryLabel(String entry) {
        return ENTRY_LABELS.getOrDefault(entry, entry);
    }

    /** 全部内置入口（按字典序）。 */
    public static List<String> knownEntries() {
        return ENTRY_LABELS.keySet().stream().sorted().toList();
    }

    /** 浅拷贝配置（列表独立）。 */
    public ApprovalConfig copy() {
        ApprovalConfig c = new ApprovalConfig();
        c.enabled = enabled;
        c.requireFor = requireFor == null ? new ArrayList<>() : new ArrayList<>(requireFor);
        c.ttlMinutes = ttlMinutes;
        c.maxRequests = maxRequests;
        return c;
    }
}
