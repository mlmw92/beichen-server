package com.inspur.beichen.ingest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MetricEnricherTest {

    @Test
    void fillsNodeAndGroupWithoutOverridingInstanceGroup() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        Metric m1 = new Metric();
        m1.name = "cpu_usage";
        m1.value = 1;
        Metric m2 = new Metric();
        m2.name = "mysql_instance_up";
        m2.labels = Map.of("group", "db-cluster", "instance", "10.0.0.1:3306");
        p.metrics = List.of(m1, m2);

        List<Metric> out = new MetricEnricher().enrich(p);

        assertEquals("h1", out.get(0).node);
        assertEquals("prod", out.get(0).labels.get("group"));
        assertEquals("db-cluster", out.get(1).labels.get("group"));
    }

    @Test
    void derivesProcessAndInstanceUpMetrics() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        p.metrics = List.of();
        ProcessStat ps = new ProcessStat();
        ps.pid = 42;
        ps.name = "nginx";
        ps.cpu = 1.5;
        ps.mem = 2.5;
        p.processes = List.of(ps);
        ReportPayload.MySQLInstance mysql = new ReportPayload.MySQLInstance();
        mysql.instance = "10.0.0.1:3306";
        mysql.up = true;
        p.mysqlInstances = List.of(mysql);

        List<Metric> out = new MetricEnricher().enrich(p);

        assertTrue(out.stream().anyMatch(m -> m.name.equals("proc_cpu") && m.labels.get("pid").equals("42")));
        assertTrue(out.stream().anyMatch(m -> m.name.equals("proc_mem") && m.labels.get("comm").equals("nginx")));
        assertTrue(out.stream().anyMatch(m -> m.name.equals("mysql_instance_up") && m.value == 1));
    }

    @Test
    void existingInstanceUpWithoutInstanceLabelPreventsDuplicate() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        Metric existing = new Metric();
        existing.name = "mysql_instance_up";
        existing.labels = Map.of("group", "db-cluster");
        p.metrics = List.of(existing);
        ReportPayload.MySQLInstance mysql = new ReportPayload.MySQLInstance();
        mysql.instance = "10.0.0.1:3306";
        mysql.up = true;
        p.mysqlInstances = List.of(mysql);

        List<Metric> out = new MetricEnricher().enrich(p);

        assertEquals(1, out.stream().filter(m -> "mysql_instance_up".equals(m.name)).count());
    }

    @Test
    void postgresInstanceUpCarriesDatabaseLabel() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        ReportPayload.PostgresInstance pg = new ReportPayload.PostgresInstance();
        pg.instance = "10.0.0.1:5432";
        pg.database = "app";
        pg.up = true;
        p.postgresInstances = List.of(pg);

        List<Metric> out = new MetricEnricher().enrich(p);

        Metric up = out.stream().filter(m -> "postgres_instance_up".equals(m.name)).findFirst().orElseThrow();
        assertEquals("app", up.labels.get("database"));
    }

    @Test
    void nullInstanceFieldDoesNotCrash() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        ReportPayload.MySQLInstance mysql = new ReportPayload.MySQLInstance();
        mysql.instance = null;
        mysql.up = true;
        p.mysqlInstances = List.of(mysql);

        List<Metric> out = new MetricEnricher().enrich(p);

        Metric up = out.stream().filter(m -> "mysql_instance_up".equals(m.name)).findFirst().orElseThrow();
        assertEquals("", up.labels.get("instance"));
    }

    @Test
    void derivesNginxAccessMetricsAndRates() {
        ReportPayload p = new ReportPayload();
        p.node = "h1";
        p.group = "prod";
        p.reportAt = 1_765_584_000_000L;
        ReportPayload.NginxAccessStat st = new ReportPayload.NginxAccessStat();
        st.instance = "10.0.0.1:80";
        st.group = "web";
        st.periodSec = 60;
        st.requests = 120;
        st.bytes = 6000;
        st.avgLatency = 12.5;
        st.statusCount = Map.of("200", 100.0, "500", 20.0);
        p.nginxAccessStats = List.of(st);

        List<Metric> out = new MetricEnricher().enrich(p);

        assertEquals(120, value(out, "nginx_access_requests"));
        assertEquals(6000, value(out, "nginx_access_bytes"));
        assertEquals(2, value(out, "nginx_access_requests_rate"));
        assertEquals(100, value(out, "nginx_access_bytes_rate"));
        assertEquals(12.5, value(out, "nginx_access_avg_latency"));
        Metric byStatus = out.stream()
                .filter(m -> "nginx_access_requests_by_status".equals(m.name) && "500".equals(m.labels.get("status")))
                .findFirst().orElseThrow();
        assertEquals(20, byStatus.value);
        assertEquals("web", byStatus.labels.get("group"));
        assertEquals("10.0.0.1:80", byStatus.labels.get("instance"));
    }

    private static double value(List<Metric> metrics, String name) {
        return metrics.stream().filter(m -> name.equals(m.name)).findFirst().orElseThrow().value;
    }
}
