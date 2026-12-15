package com.inspur.beichen.ops;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class OpsCatalog {

    public static final String NODE_DIAGNOSTICS = "node.diagnostics";
    public static final String SVC_STATUS = "svc.status";
    public static final String SVC_RESTART = "svc.restart";

    private static final String UNIT_PATTERN = "^[A-Za-z0-9@._-]+\\.service$";

    /** 界面分组的固定顺序（与 Go 版一致，未列出的分组排最后）。 */
    private static final List<String> GROUP_ORDER = List.of("节点", "服务", "容器操作", "文件");

    private static final List<OpsAction> ACTIONS = List.of(
            new OpsAction(NODE_DIAGNOSTICS, "节点诊断包", "节点",
                    "一次性拉取该节点的只读诊断信息（负载、内存、磁盘、失败的服务单元、监听端口）",
                    true, List.of()),
            new OpsAction(SVC_STATUS, "查询服务状态", "服务",
                    "查询某个 systemd 单元的 active/enabled 状态与最近日志（只读）",
                    true, List.of(new OpsAction.Param("unit", "服务单元", true,
                    UNIT_PATTERN, "nginx.service", "systemd 单元名，需以 .service 结尾"))),
            new OpsAction(SVC_RESTART, "重启服务", "服务",
                    "重启某个 systemd 单元。默认不可用：需要目标机器在 agent.yaml 的 guards.ops 里显式开启写操作并列出该单元",
                    false, List.of(new OpsAction.Param("unit", "服务单元", true,
                    UNIT_PATTERN, "nginx.service", "systemd 单元名，需以 .service 结尾，且必须在目标机器的允许清单里")))
    );

    private OpsCatalog() {
    }

    /** 动作目录（稳定排序：先按分组顺序、组内只读优先、最后按 kind）。 */
    public static List<OpsAction> actions() {
        List<OpsAction> out = new ArrayList<>(ACTIONS);
        out.sort(Comparator
                .comparingInt((OpsAction a) -> groupRank(a.group()))
                .thenComparing(OpsAction::group)
                .thenComparing(OpsAction::readOnly, Comparator.reverseOrder())
                .thenComparing(OpsAction::kind));
        return out;
    }

    private static int groupRank(String group) {
        int i = GROUP_ORDER.indexOf(group);
        return i < 0 ? GROUP_ORDER.size() : i;
    }

    public static OpsAction find(String kind) {
        if (kind == null) {
            return null;
        }
        return ACTIONS.stream().filter(a -> a.kind().equals(kind)).findFirst().orElse(null);
    }
}
