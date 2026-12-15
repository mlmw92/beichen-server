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

    public String kind;
    public String cluster;
    public String namespace;
    public List<String> columns = new ArrayList<>();
    public List<List<String>> rows = new ArrayList<>();
    public int total;
    public boolean truncated;
    public long fetchedAt;
    public String notice;

    public static ContainerQueryResult create(String kind, String endpoint, List<String> columns) {
        ContainerQueryResult r = new ContainerQueryResult();
        r.kind = kind;
        r.cluster = endpoint;
        r.columns = new ArrayList<>(columns);
        r.fetchedAt = System.currentTimeMillis();
        return r;
    }

    public void addRow(String... row) {
        rows.add(List.of(row));
    }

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
