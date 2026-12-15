package com.inspur.beichen.host;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 分组管理接口：查询/创建/删除分组，以及设置节点所属分组与显示名。
 */
@RestController
public class GroupController {

    /** 状态库 JDBC 模板（node_groups / nodes 表）。 */
    private final JdbcTemplate jdbc;
    /** 节点注册表（内存态 + 持久化同步）。 */
    private final NodeRegistry nodes;

    /** 创建 GroupController 实例，接收JdbcTemplate、NodeRegistry。 */
    public GroupController(JdbcTemplate jdbc, NodeRegistry nodes) {
        this.jdbc = jdbc;
        this.nodes = nodes;
    }

    /**
     * 列出分组；非全局主体按可访问分组过滤；若缺少 default 分组则补入。
     */
    @GetMapping("/api/v1/groups")
    @RequirePermission("groups:read")
    public Map<String, Object> list(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        List<Map<String, Object>> groups = jdbc.query("""
                SELECT name, description, created_at FROM node_groups ORDER BY name
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString("name"));
            m.put("description", rs.getString("description"));
            m.put("createdAt", rs.getLong("created_at"));
            return m;
        });
        if (p != null && !p.isGlobal()) {
            groups.removeIf(g -> !p.canAccessGroup((String) g.get("name")));
        }
        boolean hasDefault = groups.stream().anyMatch(g -> "default".equals(g.get("name")));
        if (!hasDefault) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", "default");
            d.put("description", "默认分组");
            d.put("createdAt", 0L);
            groups.add(0, d);
        }
        return Map.of("groups", groups);
    }

    /** 创建或更新分组描述（同名则覆盖描述）。 */
    @PostMapping("/api/v1/groups")
    @RequirePermission("groups:write")
    public Map<String, Object> create(@RequestBody GroupRequest req) {
        if (req.name() == null || req.name().isBlank()) {
            throw new IllegalArgumentException("分组名不能为空");
        }
        jdbc.update("""
                INSERT INTO node_groups(name, description, created_at) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE description=VALUES(description)
                """, req.name(), req.description() == null ? "" : req.description(), System.currentTimeMillis());
        return Map.of("status", "ok");
    }

    /** 删除分组，并把该分组下节点回退到 default 分组。 */
    @DeleteMapping("/api/v1/groups/{name}")
    @RequirePermission("groups:write")
    public Map<String, Object> delete(@PathVariable String name) {
        jdbc.update("DELETE FROM node_groups WHERE name=?", name);
        jdbc.update("UPDATE nodes SET group_name='default' WHERE group_name=?", name);
        for (Node n : nodes.listHostNodes()) {
            if (name.equals(n.group)) {
                nodes.setGroup(n.hostname, "default");
            }
        }
        return Map.of("status", "ok");
    }

    /** 设置节点所属分组；需具备该节点当前分组的访问权限。 */
    @PutMapping("/api/v1/nodes/{name}/group")
    @RequirePermission("nodes:write")
    public Map<String, Object> setGroup(@PathVariable String name, @RequestBody GroupUpdateRequest req,
                                        @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Node n = nodes.get(name).orElse(null);
        if (n == null) {
            throw new IllegalArgumentException("节点不存在");
        }
        if (p != null && !p.isGlobal() && !p.canAccessGroup(n.group)) {
            throw new SecurityException("无权操作该节点");
        }
        if (req.group() == null || req.group().isBlank()) {
            throw new IllegalArgumentException("分组名不能为空");
        }
        nodes.setGroup(name, req.group());
        return Map.of("status", "ok");
    }

    /** 设置节点显示名（最多 64 个码点）；需具备该节点当前分组的访问权限。 */
    @PutMapping("/api/v1/nodes/{name}/display-name")
    @RequirePermission("nodes:write")
    public Map<String, Object> setDisplayName(@PathVariable String name, @RequestBody DisplayNameRequest req,
                                              @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Node n = nodes.get(name).orElse(null);
        if (n == null) {
            throw new IllegalArgumentException("节点不存在");
        }
        if (p != null && !p.isGlobal() && !p.canAccessGroup(n.group)) {
            throw new SecurityException("无权操作该节点");
        }
        if (req.displayName() != null && req.displayName().codePointCount(0, req.displayName().length()) > 64) {
            throw new IllegalArgumentException("displayName too long (max 64)");
        }
        nodes.setDisplayName(name, req.displayName());
        return Map.of("status", "ok");
    }

    /** 创建/更新分组请求体。 */
    public record GroupRequest(String name, String description) {
    }

    /** 设置节点分组请求体。 */
    public record GroupUpdateRequest(String group) {
    }

    /** 设置节点显示名请求体。 */
    public record DisplayNameRequest(String displayName) {
    }
}
