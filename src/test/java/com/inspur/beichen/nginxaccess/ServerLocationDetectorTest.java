package com.inspur.beichen.nginxaccess;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** 服务器所在地自动探测：公网出口地理直出、出口 IP 解析、本机网卡兜底与默认值。 */
class ServerLocationDetectorTest {

    private static final GeoDb GEO = new GeoDb("");

    @Test
    void normalizesProvinceNames() {
        assertEquals("北京", ServerLocationDetector.normalizeProvince("北京市"));
        assertEquals("上海", ServerLocationDetector.normalizeProvince("上海市"));
        assertEquals("广西", ServerLocationDetector.normalizeProvince("广西壮族自治区"));
        assertEquals("新疆", ServerLocationDetector.normalizeProvince("新疆维吾尔自治区"));
        assertEquals("内蒙古", ServerLocationDetector.normalizeProvince("内蒙古自治区"));
        assertEquals("香港", ServerLocationDetector.normalizeProvince("香港"));
        assertEquals("广东", ServerLocationDetector.normalizeProvince("广东省"));
        assertEquals("北京", ServerLocationDetector.normalizeProvince("北京"));
    }

    @Test
    void extractsFirstIpv4FromEgressResponse() {
        assertEquals("114.114.114.114", ServerLocationDetector.extractIp("ip: 114.114.114.114\n"));
        assertEquals("223.5.5.5", ServerLocationDetector.extractIp("223.5.5.5"));
        assertEquals("", ServerLocationDetector.extractIp("no address here"));
        assertEquals("", ServerLocationDetector.extractIp(""));
    }

    @Test
    void detectsProvinceFromEgressGeoText() {
        List<ServerLocationDetector.EgressService> services = List.of(
                new ServerLocationDetector.EgressService("http://ipip",
                        ServerLocationDetector.IPIP_GEO_PATTERN));
        ServerLocationDetector detector = new ServerLocationDetector(GEO, services,
                url -> "当前 IP：1.2.3.4  来自于：上海市 电信", List::of);
        assertEquals("上海", detector.province());
    }

    @Test
    void detectsProvinceFromEgressIpUsingGeoLibrary() {
        List<ServerLocationDetector.EgressService> services = List.of(
                new ServerLocationDetector.EgressService("http://ip", null));
        ServerLocationDetector detector = new ServerLocationDetector(GEO, services,
                url -> "223.5.5.5", List::of);
        assertEquals("浙江", detector.province());
    }

    @Test
    void fallsBackToLocalPublicIpThenDefaultBeijingAndCaches() {
        AtomicInteger calls = new AtomicInteger();
        Function<String, String> fetch = url -> {
            calls.incrementAndGet();
            return "";
        };
        ServerLocationDetector local = new ServerLocationDetector(GEO,
                List.of(new ServerLocationDetector.EgressService("http://ip", null)),
                fetch, () -> List.of("223.5.5.5"));
        assertEquals("浙江", local.province());

        ServerLocationDetector fallback = new ServerLocationDetector(GEO,
                List.of(new ServerLocationDetector.EgressService("http://ip", null)),
                fetch, List::of);
        assertEquals("北京", fallback.province(), "全部失败时回退默认北京");
        int afterFirst = calls.get();
        assertEquals("北京", fallback.province());
        assertEquals(afterFirst, calls.get(), "探测结果应缓存");
    }
}
