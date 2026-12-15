package com.inspur.beichen.api;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 节点查询与删除接口：按当前身份的资源范围过滤可见节点。 */
@RestController
public class NodeController {

    /** 内存节点注册表。 */
    private final NodeRegistry nodes;

    /** 注入节点注册表。 */
    public NodeController(NodeRegistry nodes) {
        this.nodes = nodes;
    }

    /** 列出主机节点；受限身份只返回其可见分组内的节点。 */
    @GetMapping("/api/v1/nodes")
    @RequirePermission("nodes:read")
    public Map<String, Object> list(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        List<Node> all = nodes.listHostNodes();
        if (p != null && !p.isGlobal()) {
            all = all.stream().filter(n -> p.canAccessGroup(n.group)).toList();
        }
        return Map.of("nodes", all);
    }

    /** 按名称查询单个节点；不存在或超出范围统一返回 404，避免泄露节点是否存在。 */
    @GetMapping("/api/v1/nodes/{name}")
    @RequirePermission("nodes:read")
    public ResponseEntity<?> get(@PathVariable String name,
                                 @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        return nodes.get(name)
                .filter(n -> p == null || p.isGlobal() || p.canAccessGroup(n.group))
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "node not found")));
    }

    /** 删除节点；不存在或超出范围返回 404，成功返回 status=ok。 */
    @DeleteMapping("/api/v1/nodes/{name}")
    @RequirePermission("nodes:write")
    public ResponseEntity<?> delete(@PathVariable String name,
                                    @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false) AuthPrincipal p) {
        Node n = nodes.get(name).orElse(null);
        if (n == null || (p != null && !p.isGlobal() && !p.canAccessGroup(n.group))) {
            return ResponseEntity.status(404).body(Map.of("error", "node not found"));
        }
        nodes.remove(name);
        return ResponseEntity.ok(Map.of("status", "ok"));
    }
}
