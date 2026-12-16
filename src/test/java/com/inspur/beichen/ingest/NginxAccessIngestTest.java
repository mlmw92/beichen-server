package com.inspur.beichen.ingest;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.nginxaccess.Geo;
import com.inspur.beichen.nginxaccess.GeoDb;
import com.inspur.beichen.nginxaccess.NginxAccessWindow;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Agent 上报的 Nginx 访问日志聚合统计进入访问分析滑动窗口。 */
class NginxAccessIngestTest {

    @Test
    void reportFeedsNginxAccessWindowWithNodeFallback() {
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override public List<com.inspur.beichen.node.Node> loadAll() { return List.of(); }
            @Override public void upsert(com.inspur.beichen.node.Node node) { }
            @Override public void flushHeartbeats(List<Heartbeat> states) { }
        });
        RemoteWriteClient writer = new RemoteWriteClient("http://127.0.0.1:1", "/api/v1/write", 1) {
            @Override
            public void write(List<Metric> metrics) {
            }
        };
        AgentAuth auth = new AgentAuth(new LegacyConfig.AgentAuth(false, ""));
        IngestController controller = new IngestController(auth, nodes, new MetricEnricher(), writer);
        NginxAccessWindow window = new NginxAccessWindow(new Geo(new GeoDb("")), Duration.ofHours(1));
        controller.setNginxAccessWindow(window);

        ReportPayload p = new ReportPayload();
        p.node = "web-01";
        p.group = "g1";
        p.metrics = List.of();
        ReportPayload.NginxAccessStat st = new ReportPayload.NginxAccessStat();
        st.instance = "127.0.0.1:80";
        st.periodSec = 60;
        st.requests = 120;
        st.bytes = 1200;
        st.statusCount = Map.of("200", 120.0);
        st.topUris = List.of();
        ReportPayload.IPCount ip = new ReportPayload.IPCount();
        ip.ip = "114.114.114.114";
        ip.requests = 120;
        ip.bytes = 1200;
        st.topIps = List.of(ip);
        p.nginxAccessStats = List.of(st);

        ResponseEntity<Map<String, Object>> res = controller.report(null, p);
        assertEquals(200, res.getStatusCode().value());

        NginxAccessWindow.Summary summary = window.summary();
        assertEquals(120.0, summary.totalRequests);
        assertEquals(1200.0, summary.totalBytes);
        assertTrue(summary.instanceSummaries.containsKey("web-01|127.0.0.1:80"),
                "上报体 node 应回填到访问统计，使实例按 node|instance 归并");
        assertEquals("中国", summary.topIps.get(0).country);
        assertEquals("江苏", summary.topIps.get(0).province);
    }
}
