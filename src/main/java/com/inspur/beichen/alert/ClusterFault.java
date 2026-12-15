package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 集群状态损坏判定，逐条对照 Go 版 {@code ClassifyClusterFault}。
 *
 * <p>判定输入集中在一个 {@link Member} 上，页面展示与告警共用同一实现，
 * 避免「页面正常、告警脑裂」的结论分叉。</p>
 */
public final class ClusterFault {

    /**
     * 一个集群成员实例及其健康判定所需的全部信息。
     *
     * @param node          成员所在节点
     * @param instance      实例地址
     * @param group         所属分组
     * @param role          角色（PRIMARY/primary/master 等）
     * @param topology      拓扑类型（cluster 等）
     * @param up            实例是否可达
     * @param value         指标值
     * @param singlePrimary 是否单主模式（null 表示未知）
     * @param view          该成员看到的组视图（成员列表，null 表示未上报）
     * @param viewStates    该成员看到的组内成员状态映射（主机 -> 状态）
     */
    public record Member(String node, String instance, String group, String role, String topology,
                         boolean up, double value, Boolean singlePrimary,
                         List<String> view, Map<String, String> viewStates) {
    }

    /** 单个成员上报的组视图。 */
    private record View(String instance, List<String> members) {
    }

    /** 工具类，禁止实例化。 */
    private ClusterFault() {
    }

    /** 返回空字符串表示健康，否则返回可读的故障说明。 */
    public static String classify(List<Member> members) {
        int alive = 0;
        int primaries = 0;
        boolean hasRoleInfo = false;
        int modeSingle = 0;
        int modeMulti = 0;
        List<View> views = new ArrayList<>();

        for (Member m : members) {
            if (m.singlePrimary() != null) {
                if (m.singlePrimary()) {
                    modeSingle++;
                } else {
                    modeMulti++;
                }
            }
            if (m.view() != null) {
                views.add(new View(m.instance(), m.view()));
            }
            if (m.role() != null && !m.role().isEmpty()) {
                hasRoleInfo = true;
            }
            if (!m.up()) {
                continue;
            }
            alive++;
            if (isPrimary(m.role())) {
                primaries++;
            }
        }
        if (alive == 0) {
            // 全部不可达：交由「服务离线」规则处理，避免同一故障双重告警。
            return "";
        }

        String msg = viewSplitMessage(views);
        if (!msg.isEmpty()) {
            return msg;
        }
        msg = unreadyMembersMessage(members);
        if (!msg.isEmpty()) {
            return msg;
        }
        msg = missingFromGroupMessage(members);
        if (!msg.isEmpty()) {
            return msg;
        }
        if (modeSingle > 0 && modeMulti > 0) {
            return "模式配置不一致（同类实例中同时存在单主与多主模式），角色判定不可信";
        }
        if (!hasRoleInfo) {
            // 该类型没有主从角色概念（如 Kubernetes），不做主库个数判定。
            return "";
        }
        if (primaries == 0) {
            return "无主（缺少 PRIMARY/主库），集群无法写入";
        }
        if (modeMulti > 0) {
            if (primaries != alive) {
                return "多主模式下的角色不一致（" + primaries + " 个主库 / "
                        + alive + " 个在线成员），请检查 single_primary_mode 配置";
            }
            return "";
        }
        if (primaries > 1) {
            return "多主（检测到 " + primaries + " 个 PRIMARY/主库），疑似脑裂（单主模式下仅允许 1 个主库）";
        }
        return "";
    }

    /** 判断角色是否为主库（兼容大小写 PRIMARY 与 master）。 */
    private static boolean isPrimary(String role) {
        return "PRIMARY".equals(role) || "primary".equals(role) || "master".equals(role);
    }

    /** 检查各成员上报的组视图是否一致，不一致时返回分裂说明。 */
    private static String viewSplitMessage(List<View> views) {
        if (views.size() < 2) {
            return "";
        }
        List<View> sorted = new ArrayList<>(views);
        sorted.sort((a, b) -> a.instance().compareTo(b.instance()));
        View base = sorted.get(0);
        for (View v : sorted.subList(1, sorted.size())) {
            if (base.members().size() == v.members().size()
                    && sameMembers(base.members(), v.members())) {
                continue;
            }
            return "组视图分裂：各节点看到的成员集合不一致（"
                    + base.instance() + " 看到 " + base.members().size() + " 个成员，"
                    + v.instance() + " 看到 " + v.members().size() + " 个），疑似脑裂或重复引导";
        }
        return "";
    }

    /** 找出「所有观察者一致认为未 ONLINE」的组内成员。 */
    private static String unreadyMembersMessage(List<Member> members) {
        Map<String, Integer> reported = new HashMap<>();
        Map<String, String> notOnline = new LinkedHashMap<>();
        Map<String, Boolean> seenOnline = new HashMap<>();
        for (Member m : members) {
            if (m.viewStates() == null) {
                continue;
            }
            for (Map.Entry<String, String> e : m.viewStates().entrySet()) {
                String host = e.getKey();
                String state = e.getValue();
                reported.merge(host, 1, Integer::sum);
                if ("ONLINE".equals(state)) {
                    seenOnline.put(host, true);
                    continue;
                }
                notOnline.put(host, state);
            }
        }
        List<String> items = new ArrayList<>();
        for (Map.Entry<String, String> e : notOnline.entrySet()) {
            String host = e.getKey();
            if (reported.getOrDefault(host, 0) == 0 || seenOnline.getOrDefault(host, false)) {
                continue;
            }
            items.add(host + "=" + e.getValue());
        }
        if (items.isEmpty()) {
            return "";
        }
        items.sort(String::compareTo);
        int total = items.size();
        if (items.size() > 3) {
            items = new ArrayList<>(items.subList(0, 3));
            items.add("…");
        }
        return "组内有 " + total + " 个成员未就绪（" + String.join("、", items)
                + "），成员可达但未真正参与组复制";
    }

    /** 识别「集群里有的实例在组内、有的完全不在组内」。 */
    private static String missingFromGroupMessage(List<Member> members) {
        List<String> reporting = new ArrayList<>();
        List<String> silent = new ArrayList<>();
        for (Member m : members) {
            if (m.topology() == null || !m.topology().equalsIgnoreCase("cluster")) {
                continue;
            }
            if (m.view() != null) {
                reporting.add(m.instance());
            } else {
                silent.add(m.instance());
            }
        }
        if (reporting.isEmpty() || silent.isEmpty()) {
            return "";
        }
        silent.sort(String::compareTo);
        int total = silent.size();
        List<String> shown = silent;
        if (shown.size() > 3) {
            shown = new ArrayList<>(shown.subList(0, 3));
            shown.add("…");
        }
        return "有 " + total + " 个实例未在组复制中（" + String.join("、", shown)
                + "），组内其余成员正常，疑似实例已掉出集群";
    }

    /** 忽略顺序比较两个成员集合是否相同。 */
    private static boolean sameMembers(List<String> a, List<String> b) {
        if (a.size() != b.size()) {
            return false;
        }
        List<String> sa = new ArrayList<>(a);
        List<String> sb = new ArrayList<>(b);
        sa.sort(String::compareTo);
        sb.sort(String::compareTo);
        return sa.equals(sb);
    }
}
