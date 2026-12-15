package com.inspur.beichen.asset;

import com.inspur.beichen.ingest.ReportPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 从 Agent 上报报文自动发现资产（主机与 MySQL 实例）并建立 runs_on 关系。 */
@Component
public class AssetDiscovery {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(AssetDiscovery.class);

    /** 资产存储。 */
    private final AssetStore store;

    /** 创建 AssetDiscovery 实例，接收AssetStore。 */
    public AssetDiscovery(AssetStore store) {
        this.store = store;
    }

    /** 上报主链路的资产发现。任何单个资产失败都只降级，不影响指标写入。 */
    public void discover(ReportPayload p) {
        if (p == null || p.node == null || p.node.isBlank()) {
            return;
        }
        Asset host = null;
        try {
            Map<String, String> attrs = new LinkedHashMap<>();
            put(attrs, "ip", p.ip);
            put(attrs, "os", p.os);
            put(attrs, "arch", p.arch);
            put(attrs, "group", p.group);
            put(attrs, "version", p.version);
            put(attrs, "mode", p.mode);
            if (p.labels != null) {
                for (Map.Entry<String, String> e : p.labels.entrySet()) {
                    put(attrs, "label." + e.getKey(), e.getValue());
                }
            }
            host = store.upsertDiscovered(AssetStore.TYPE_HOST, p.node, p.node, p.node, attrs);
        } catch (RuntimeException e) {
            LOG.warn("主机资产发现失败 node={}", p.node, e);
        }
        if (p.mysqlInstances != null) {
            for (ReportPayload.MySQLInstance m : p.mysqlInstances) {
                if (m == null || m.instance == null || m.instance.isBlank()) {
                    continue;
                }
                try {
                    Map<String, String> attrs = new LinkedHashMap<>();
                    put(attrs, "instance", m.instance);
                    put(attrs, "name", m.name);
                    put(attrs, "role", m.role);
                    put(attrs, "topology", m.topology);
                    put(attrs, "group", m.group);
                    put(attrs, "clusterName", m.clusterName);
                    put(attrs, "version", m.version);
                    attrs.put("up", m.up ? "1" : "0");
                    String name = m.name == null || m.name.isBlank() ? "mysql" : m.name;
                    Asset instance = store.upsertDiscovered(AssetStore.TYPE_MIDDLEWARE,
                            "mysql:" + m.instance, name, p.node, attrs);
                    linkToHost(instance, host);
                } catch (RuntimeException e) {
                    LOG.warn("MySQL 资产发现失败 instance={}", m.instance, e);
                }
            }
        }
    }

    /** 建立「实例运行于主机」关系，供影响面的关系邻域使用。 */
    private void linkToHost(Asset instance, Asset host) {
        if (instance == null || host == null) {
            return;
        }
        try {
            store.linkDiscovered(instance.id, host.id, "runs_on");
        } catch (RuntimeException e) {
            LOG.warn("资产关系写入失败 instance={}", instance.naturalKey, e);
        }
    }

    /** 仅当值非空白时写入属性。 */
    private static void put(Map<String, String> m, String k, String v) {
        if (v != null && !v.isBlank()) {
            m.put(k, v);
        }
    }
}
