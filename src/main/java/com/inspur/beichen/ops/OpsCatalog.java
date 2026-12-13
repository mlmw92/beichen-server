package com.inspur.beichen.ops;

import java.util.List;

public final class OpsCatalog {

    public static final String NODE_DIAGNOSTICS = "node.diagnostics";
    public static final String SVC_STATUS = "svc.status";
    public static final String SVC_RESTART = "svc.restart";

    private static final String UNIT_PATTERN = "^[A-Za-z0-9@._-]+\\.service$";

    private OpsCatalog() {
    }

    /** 首轮只开放只读动作；写动作需要 Agent 本机护栏，留给后续计划。 */
    public static List<OpsAction> readOnlyActions() {
        return List.of(
                new OpsAction(NODE_DIAGNOSTICS, "节点诊断包", "节点",
                        "一次性拉取该节点的只读诊断信息（负载、内存、磁盘、失败的服务单元、监听端口）",
                        true, List.of()),
                new OpsAction(SVC_STATUS, "查询服务状态", "服务",
                        "查询某个 systemd 单元的 active/enabled 状态与最近日志（只读）",
                        true, List.of(new OpsAction.Param("unit", "服务单元", true,
                        UNIT_PATTERN, "nginx.service", "systemd 单元名，需以 .service 结尾")))
        );
    }

    public static OpsAction find(String kind) {
        return readOnlyActions().stream().filter(a -> a.kind().equals(kind)).findFirst().orElse(null);
    }
}
