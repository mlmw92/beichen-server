package com.inspur.beichen.auth;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 权限目录与内置角色。与英招 v1.45.1 的 auth/model.go 对齐。
 */
public final class PermissionCatalog {

    public static final String ROLE_SUPER_ADMIN = "超级管理员";
    public static final String ROLE_OPS_ADMIN = "运维管理员";
    public static final String ROLE_ALERT_ADMIN = "告警管理员";
    public static final String ROLE_SECURITY_ADMIN = "安全管理员";
    public static final String ROLE_READ_ONLY = "只读用户";
    public static final String ROLE_AUDITOR = "审计用户";

    /** 工具类不允许实例化。 */
    private PermissionCatalog() {
    }

    /** 返回全部权限点 key（去重并保持目录顺序）。 */
    public static List<String> allKeys() {
        Set<String> keys = new LinkedHashSet<>();
        for (Domain group : catalog()) {
            for (Item item : group.items()) {
                keys.add(item.key());
            }
        }
        return new ArrayList<>(keys);
    }

    /**
     * 单个权限点。
     *
     * @param key         权限点标识（如 nodes:read）
     * @param description 中文说明
     */
    public record Item(String key, String description) {
    }

    /**
     * 权限业务域分组。
     *
     * @param domain 域名（中文）
     * @param items  该域下的权限点
     */
    public record Domain(String domain, List<Item> items) {
    }

    /**
     * 权限点按业务域分组返回，域名为中文，供角色编辑页直接展示。
     */
    public static List<Domain> catalog() {
        return List.of(
                domain("仪表盘", "dashboard:read", "查看概览", "dashboard:write", "管理自定义仪表盘"),
                domain("主机 / 节点", "nodes:read", "查看主机", "nodes:write", "管理主机"),
                domain("节点分组", "groups:read", "查看分组", "groups:write", "管理分组"),
                domain("告警", "alerts:read", "查看规则", "alerts:write", "管理规则"),
                domain("通知", "notify:read", "查看渠道", "notify:write", "管理渠道"),
                domain("静默 / 维护", "silence:read", "查看", "silence:write", "管理"),
                domain("拨测", "probe:read", "查看", "probe:write", "管理"),
                domain("报告", "report:read", "查看", "report:export", "导出"),
                domain("数据导出", "metrics:export", "导出指标"),
                domain("中间件", "middleware:read", "查看", "middleware:write", "管理"),
                domain("资产", "assets:read", "查看资产台账", "assets:write", "维护资产属性",
                        "assets:export", "导出资产清单", "inspect:read", "查看配置巡检",
                        "inspect:run", "执行配置巡检"),
                domain("安全中心", "security:read", "查看", "security:write", "操作",
                        "security:export", "导出合规矩阵", "agent:secret:read", "查看 Agent 密钥"),
                domain("节点操作", "ops:read", "查看操作任务", "ops:exec", "下发操作任务（高风险）"),
                domain("容器", "container:read", "查看容器与工作负载", "docker:read", "查看 Docker 容器与镜像",
                        "container:write", "管理容器与工作负载（高风险）",
                        "docker:write", "管理 Docker 容器与镜像（高风险）"),
                domain("审批", "approval:read", "查看审批单", "approval:approve", "批准或驳回",
                        "approval:manage", "修改审批设置"),
                domain("集中日志", "logs:read", "查看集中日志"),
                domain("AI 助手", "ai:read", "查看 AI 模型配置", "ai:write", "修改 AI 模型配置与连通测试",
                        "ai:invoke", "发起 AI 调用（会把运维数据发往所配置的端点）"),
                domain("Agent", "agent:read", "查看", "agent:upgrade", "升级"),
                domain("系统", "system:upgrade", "系统升级",
                        "system:config", "系统配置（IP 地理库 / 大屏 / 品牌）",
                        "audit:read", "查看审计", "audit:export", "导出审计",
                        "users:manage", "用户管理", "roles:manage", "角色管理",
                        "roles:read", "查看角色与权限目录")
        );
    }

    /** 由成对的 (key, description) 构造一个权限域。 */
    private static Domain domain(String name, String... pairs) {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            items.add(new Item(pairs[i], pairs[i + 1]));
        }
        return new Domain(name, items);
    }

    /** 返回内置角色列表：超级管理员、运维、告警、安全、只读与审计用户。 */
    public static List<Role> builtinRoles() {
        List<Role> out = new ArrayList<>();
        out.add(role(ROLE_SUPER_ADMIN, "全部权限，可管理用户、角色、系统配置与审计", allKeys(), Scope.GLOBAL));
        out.add(role(ROLE_OPS_ADMIN, "主机、分组、Agent、中间件、拨测、报告与告警运维；不可管理权限模型",
                List.of("dashboard:read", "dashboard:write", "nodes:read", "nodes:write", "groups:read", "groups:write",
                        "middleware:read", "middleware:write", "assets:read", "assets:write", "assets:export",
                        "inspect:read", "inspect:run", "probe:read", "probe:write", "logs:read",
                        "ops:read", "ops:exec", "container:read", "docker:read",
                        "report:read", "report:export", "metrics:export", "agent:read", "agent:upgrade",
                        "alerts:read", "roles:read", "system:config", "approval:read", "approval:approve",
                        "ai:read", "ai:invoke"), Scope.GLOBAL));
        out.add(role(ROLE_ALERT_ADMIN, "告警规则、通知、静默、维护窗口",
                List.of("dashboard:read", "alerts:read", "alerts:write", "notify:read", "notify:write",
                        "silence:read", "silence:write", "nodes:read", "groups:read", "roles:read"), Scope.GLOBAL));
        out.add(role(ROLE_SECURITY_ADMIN, "安全中心、入侵防御与审计查看",
                List.of("dashboard:read", "security:read", "security:write", "security:export",
                        "agent:read", "agent:secret:read", "audit:read", "audit:export", "roles:read",
                        "approval:read", "approval:approve"), Scope.GLOBAL));
        Role readOnly = role(ROLE_READ_ONLY, "仪表盘、主机、中间件、告警与报告只读",
                List.of("dashboard:read", "nodes:read", "groups:read", "middleware:read", "assets:read",
                        "inspect:read", "alerts:read", "report:read", "roles:read"), Scope.RESTRICTED);
        out.add(readOnly);
        out.add(role(ROLE_AUDITOR, "仅查看与导出审计记录",
                List.of("audit:read", "audit:export", "security:export", "roles:read"), Scope.GLOBAL));
        return out;
    }

    /** 构造内置角色对象。 */
    private static Role role(String name, String description, List<String> permissions, String scopeMode) {
        Role r = new Role();
        r.name = name;
        r.builtin = true;
        r.description = description;
        r.permissions = new ArrayList<>(permissions);
        r.scopeMode = scopeMode;
        return r;
    }
}
