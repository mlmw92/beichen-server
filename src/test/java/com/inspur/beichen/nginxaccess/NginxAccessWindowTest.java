package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.ingest.ReportPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Nginx 访问日志地理聚合窗口：汇总、地理点、实例拆分与 TTL 重置。 */
class NginxAccessWindowTest {

    private static GeoDb sharedDb;
    private AtomicLong now;
    private NginxAccessWindow window;

    @BeforeEach
    void setUp() {
        if (sharedDb == null) {
            sharedDb = new GeoDb("");
        }
        now = new AtomicLong(1_700_000_000_000L);
        window = new NginxAccessWindow(new Geo(sharedDb), Duration.ofHours(1), now::get);
    }

    private static ReportPayload.NginxAccessStat stat(String node, String instance) {
        ReportPayload.NginxAccessStat st = new ReportPayload.NginxAccessStat();
        st.node = node;
        st.instance = instance;
        st.periodSec = 60;
        st.requests = 100;
        st.bytes = 1000;
        st.statusCount = new java.util.LinkedHashMap<>();
        st.statusCount.put("200", 90.0);
        st.statusCount.put("404", 10.0);
        st.topUris = List.of(nameCount("/a", 60), nameCount("/b", 40));
        st.topIps = List.of(ipCount("114.114.114.114", 70, 700), ipCount("8.8.8.8", 30, 300));
        return st;
    }

    private static ReportPayload.NameCount nameCount(String name, double count) {
        ReportPayload.NameCount n = new ReportPayload.NameCount();
        n.name = name;
        n.count = count;
        return n;
    }

    private static ReportPayload.IPCount ipCount(String ip, double requests, double bytes) {
        ReportPayload.IPCount c = new ReportPayload.IPCount();
        c.ip = ip;
        c.requests = requests;
        c.bytes = bytes;
        return c;
    }

    @Test
    void addAggregatesTotalsStatusUrisIpsAndInstances() {
        window.add(List.of(stat("web-01", "127.0.0.1:80")));
        NginxAccessWindow.Summary s = window.summary();

        assertEquals(100, s.totalRequests);
        assertEquals(1000, s.totalBytes);
        assertEquals(1.67, s.totalRate);
        assertEquals(90.0, s.statusCounts.get("200"));
        assertEquals(10.0, s.statusCounts.get("404"));
        assertEquals(2, s.topUris.size());
        assertEquals("/a", s.topUris.get(0).name);
        assertEquals(60.0, s.topUris.get(0).count);
        assertEquals(2, s.topIps.size());
        NginxAccessWindow.IPAgg first = s.topIps.get(0);
        assertEquals("114.114.114.114", first.ip);
        assertEquals("中国", first.country);
        assertEquals("江苏", first.province);
        assertEquals(70.0, first.requests);
        assertEquals("8.8.8.8", s.topIps.get(1).ip);
        assertEquals("美国", s.topIps.get(1).country);

        String key = "web-01|127.0.0.1:80";
        assertEquals(1, s.instances.size());
        assertEquals(100.0, s.instances.get(key).requests);
        assertEquals(1000.0, s.instances.get(key).bytes);
        assertEquals(1.67, s.instances.get(key).rate);
        assertEquals(1, s.instanceSummaries.size());
        NginxAccessWindow.InstanceSummary is = s.instanceSummaries.get(key);
        assertEquals(100.0, is.totalRequests);
        assertEquals(1.67, is.totalRate);
        assertEquals(90.0, is.statusCounts.get("200"));
        assertEquals(2, is.topUris.size());
        assertEquals(2, is.topIps.size());
    }

    @Test
    void pointsSeparateChinaProvincesFromWorldCountries() {
        window.add(List.of(stat("web-01", "127.0.0.1:80")));

        List<NginxAccessWindow.Point> cn = window.pointsFor("cn", "");
        assertEquals(1, cn.size(), "国外 IP 不计入中国省份地图");
        assertEquals("江苏", cn.get(0).name);
        assertEquals(70.0, cn.get(0).requests);
        assertEquals(700.0, cn.get(0).bytes);

        List<NginxAccessWindow.Point> world = window.pointsFor("world", "");
        assertEquals(2, world.size());
        assertEquals("中国", world.get(0).name);
        assertEquals("China", world.get(0).countryEn);
        assertEquals(70.0, world.get(0).requests);
        assertEquals("美国", world.get(1).name);
        assertEquals("United States", world.get(1).countryEn);

        assertEquals(1, window.pointsFor("cn", "web-01|127.0.0.1:80").size());
        assertTrue(window.pointsFor("cn", "unknown|inst").isEmpty());
    }

    @Test
    void mergesMultipleReportsForSameInstanceAndCapsTopLists() {
        List<ReportPayload.NginxAccessStat> stats = new ArrayList<>();
        ReportPayload.NginxAccessStat second = stat("web-01", "127.0.0.1:80");
        second.requests = 50;
        second.bytes = 500;
        second.periodSec = 30;
        second.topUris = List.of(nameCount("/c", 50));
        second.topIps = List.of(ipCount("114.114.114.114", 50, 500));
        stats.add(stat("web-01", "127.0.0.1:80"));
        stats.add(second);
        window.add(stats);

        NginxAccessWindow.Summary s = window.summary();
        assertEquals(150.0, s.totalRequests);
        assertEquals(1500.0, s.totalBytes);
        assertEquals(150.0 / 90, s.totalRate, 0.01);
        assertEquals(120.0, s.topIps.get(0).requests);
        assertEquals(3, s.topUris.size());

        // Top URI 最多保留 10 条，Top IP 最多保留 50 条
        ReportPayload.NginxAccessStat many = stat("web-02", "10.0.0.2:80");
        many.topUris = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            many.topUris.add(nameCount("/u" + i, 100 - i));
        }
        many.topIps = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.topIps.add(ipCount("114.114.114." + (i + 1), 100 - i, 100));
        }
        window.add(List.of(many));
        NginxAccessWindow.Summary capped = window.summary();
        assertEquals(10, capped.topUris.size());
        assertEquals(50, capped.topIps.size());
        assertEquals(10, capped.instanceSummaries.get("web-02|10.0.0.2:80").topUris.size());
        assertEquals(50, capped.instanceSummaries.get("web-02|10.0.0.2:80").topIps.size());
    }

    @Test
    void resetsWindowAfterTtlExpires() {
        window.add(List.of(stat("web-01", "127.0.0.1:80")));
        assertEquals(100.0, window.summary().totalRequests);

        now.addAndGet(Duration.ofHours(1).toMillis() + 1);
        ReportPayload.NginxAccessStat fresh = stat("web-01", "127.0.0.1:80");
        fresh.requests = 5;
        fresh.bytes = 50;
        fresh.topUris = List.of(nameCount("/new", 5));
        fresh.topIps = List.of();
        window.add(List.of(fresh));

        NginxAccessWindow.Summary s = window.summary();
        assertEquals(5.0, s.totalRequests);
        assertEquals(1, s.topUris.size());
        assertEquals("/new", s.topUris.get(0).name);
        assertTrue(s.topIps.isEmpty());
    }

    @Test
    void emptyWindowReturnsNonNullCollections() {
        NginxAccessWindow.Summary s = window.summary();
        assertEquals(0.0, s.totalRequests);
        assertEquals(0.0, s.totalRate);
        assertNotNull(s.statusCounts);
        assertNotNull(s.topUris);
        assertNotNull(s.topIps);
        assertNotNull(s.instances);
        assertNotNull(s.instanceSummaries);
        assertTrue(s.statusCounts.isEmpty());
        assertTrue(s.topUris.isEmpty());
        assertTrue(s.topIps.isEmpty());
        assertTrue(s.instances.isEmpty());
        assertTrue(s.instanceSummaries.isEmpty());
        assertTrue(window.pointsFor("cn", "").isEmpty());
    }

    @Test
    void instanceKeyFallsBackToInstanceWhenNodeBlank() {
        ReportPayload.NginxAccessStat st = stat("", "127.0.0.1:80");
        window.add(List.of(st));
        Map<String, NginxAccessWindow.InstanceRate> instances = window.summary().instances;
        assertTrue(instances.containsKey("127.0.0.1:80"));
    }
}
