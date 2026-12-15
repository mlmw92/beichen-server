package com.inspur.beichen.ops;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 运维动作目录：内置动作定义、参数校验规则与稳定排序。 */
public final class OpsCatalog {

    /** 节点诊断包（只读）。 */
    public static final String NODE_DIAGNOSTICS = "node.diagnostics";
    /** 查询服务状态（只读）。 */
    public static final String SVC_STATUS = "svc.status";
    /** 重启服务（写操作）。 */
    public static final String SVC_RESTART = "svc.restart";
    /** 分发文件（写操作）。 */
    public static final String FILE_PUSH = "file.push";

    /** systemd 单元名规则（必须以 .service 结尾）。 */
    private static final String UNIT_PATTERN = "^[A-Za-z0-9@._-]+\\.service$";
    /** 文件分发目标路径白名单：绝对路径，禁止 `..` 段与结尾斜杠（与 Go 版一致）。 */
    private static final String FILE_PATH_PATTERN =
            "^/(?:[A-Za-z0-9._-]*[A-Za-z0-9_-])(?:/(?:[A-Za-z0-9._-]*[A-Za-z0-9_-]))*$";
    /** 文件引用号规则（obf-<数字>）。 */
    private static final String FILE_REF_PATTERN = "^obf-[0-9]{1,9}$";
    /** 文件权限规则（0xxx 八进制）。 */
    private static final String FILE_MODE_PATTERN = "^0[0-7]{3}$";

    /** 界面分组的固定顺序（与 Go 版一致，未列出的分组排最后）。 */
    private static final List<String> GROUP_ORDER = List.of("节点", "服务", "容器操作", "文件");

    /** 全部内置动作。 */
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
                    UNIT_PATTERN, "nginx.service", "systemd 单元名，需以 .service 结尾，且必须在目标机器的允许清单里"))),
            new OpsAction(FILE_PUSH, "分发文件", "文件",
                    "把一个已上传的文件写到目标机器的指定路径：先校验内容摘要，把原文件改名备份，再原子替换（不会留下半截文件）。默认不可用——需要目标机器在 agent.yaml 的 guards.ops.file 里显式开启并列出允许写入的目录。单文件上限 "
                            + (OpsFileStore.MAX_BYTES >> 10) + " KiB，指令延迟约一个上报周期",
                    false, List.of(
                    new OpsAction.Param("path", "目标路径", true,
                            FILE_PATH_PATTERN, "/opt/app/conf/app.conf", "必须是绝对路径，且落在目标机器允许的目录内"),
                    new OpsAction.Param("fileId", "文件引用", true,
                            FILE_REF_PATTERN, "obf-3", "上传文件后得到的引用号"),
                    new OpsAction.Param("mode", "权限", false,
                            FILE_MODE_PATTERN, "0644", "留空按 0644；含密钥等敏感内容时可指定 0600")))
    );

    /** 工具类，禁止实例化。 */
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

    /** 分组排序权重，未列出分组排在最后。 */
    private static int groupRank(String group) {
        int i = GROUP_ORDER.indexOf(group);
        return i < 0 ? GROUP_ORDER.size() : i;
    }

    /** 按 kind 查找动作，未知返回 null。 */
    public static OpsAction find(String kind) {
        if (kind == null) {
            return null;
        }
        return ACTIONS.stream().filter(a -> a.kind().equals(kind)).findFirst().orElse(null);
    }
}
