package com.inspur.beichen.report;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 报告章节 ID、中文名与权限要求（与英招 Go 版保持一致）。 */
public final class ReportSections {

    /** 章节：主机巡检明细。 */
    public static final String HOSTS = "hosts";
    /** 章节：中间件监控明细。 */
    public static final String MIDDLEWARE = "middleware";
    /** 章节：安全中心巡检。 */
    public static final String SECURITY = "security";
    /** 章节：智能分析与预测。 */
    public static final String ANALYSIS = "analysis";
    /** 章节：资产与配置。 */
    public static final String ASSETS = "assets";
    /** 章节：容器与工作负载。 */
    public static final String CONTAINER = "container";
    /** 章节：日志。 */
    public static final String LOGS = "logs";

    /** 全部章节 ID（按报告里的出现顺序）。 */
    public static final List<String> ALL = List.of(
            HOSTS, MIDDLEWARE, SECURITY, ANALYSIS, ASSETS, CONTAINER, LOGS);

    /** 章节 ID 到中文名的映射。 */
    private static final Map<String, String> TITLES = Map.of(
            HOSTS, "主机巡检明细",
            MIDDLEWARE, "中间件监控明细",
            SECURITY, "安全中心巡检",
            ANALYSIS, "智能分析与预测",
            ASSETS, "资产与配置",
            CONTAINER, "容器与工作负载",
            LOGS, "日志");

    /** 工具类，禁止实例化。 */
    private ReportSections() {
    }

    /** 章节中文名；未知 ID 原样返回。 */
    public static String title(String id) {
        return TITLES.getOrDefault(id, id);
    }

    /** 判断章节 ID 是否合法。 */
    public static boolean valid(String id) {
        return id != null && TITLES.containsKey(id);
    }

    /** 章节要求的额外权限点；空串表示只需报告自身权限。 */
    public static String permission(String id) {
        if (id == null) {
            return "";
        }
        return switch (id) {
            case ASSETS -> "assets:read";
            case CONTAINER -> "container:read";
            case LOGS -> "logs:read";
            default -> "";
        };
    }

    /**
     * 校验并去重章节 ID；空表示全选（默认全开）。
     *
     * @throws IllegalArgumentException 含未知章节时
     */
    public static List<String> normalize(List<String> in) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String raw : in) {
            String id = raw == null ? "" : raw.trim();
            if (id.isEmpty() || !seen.add(id)) {
                continue;
            }
            if (!valid(id)) {
                throw new IllegalArgumentException("未知的报告章节：" + id);
            }
            out.add(id);
        }
        return out.isEmpty() ? null : out;
    }
}
