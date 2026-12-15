package com.inspur.beichen.container;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 容器管理面查询/写操作结果：列名 + 行的通用表格形态，与 Go 版
 * {@code model.ContainerQueryResult} 的 JSON 形状一致。
 */
public class ContainerQueryResult {

    /** 结果类型（容器/Pod/Deployment 等）。 */
    public String kind;
    /** 集群/端点标识。 */
    public String cluster;
    /** Kubernetes 命名空间（Docker 场景为空）。 */
    public String namespace;
    /** 列名列表。 */
    public List<String> columns = new ArrayList<>();
    /** 数据行。 */
    public List<List<String>> rows = new ArrayList<>();
    /** 匹配总数（可能大于 rows 行数）。 */
    public int total;
    /** 结果是否因分页或上限被截断。 */
    public boolean truncated;
    /** 数据抓取时间戳。 */
    public long fetchedAt;
    /** 附加提示信息。 */
    public String notice;

    /** 创建指定类型与列结构的空结果。 */
    public static ContainerQueryResult create(String kind, String endpoint, List<String> columns) {
        ContainerQueryResult r = new ContainerQueryResult();
        r.kind = kind;
        r.cluster = endpoint;
        r.columns = new ArrayList<>(columns);
        r.fetchedAt = System.currentTimeMillis();
        return r;
    }

    /** 追加一行数据。 */
    public void addRow(String... row) {
        rows.add(List.of(row));
    }

    /** 转为响应 JSON 映射（省略空 namespace 与 notice）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", kind);
        body.put("cluster", cluster);
        if (namespace != null && !namespace.isEmpty()) {
            body.put("namespace", namespace);
        }
        body.put("columns", columns);
        body.put("rows", rows);
        body.put("total", total);
        body.put("truncated", truncated);
        body.put("fetchedAt", fetchedAt);
        if (notice != null && !notice.isEmpty()) {
            body.put("notice", notice);
        }
        return body;
    }
}
