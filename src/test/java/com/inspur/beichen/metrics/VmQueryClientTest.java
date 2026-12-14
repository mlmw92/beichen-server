package com.inspur.beichen.metrics;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VmQueryClientTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void parsesPrometheusRangeResponse() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/api/v1/query_range", exchange -> {
            byte[] body = """
                    {"status":"success","data":{"resultType":"matrix","result":[
                      {"metric":{"node":"h1","group":"prod"},"values":[[1734000000,"12.5"],[1734000060,"13.5"]]}
                    ]}}
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        VmQueryClient client = new VmQueryClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "/api/v1/query", "/api/v1/query_range", 5);
        List<Series> series = client.queryRange("h1", "cpu_usage", Map.of(),
                1734000000000L, 1734000120000L, 60000);

        assertEquals(1, series.size());
        assertEquals("h1", series.get(0).labels().get("node"));
        assertEquals(2, series.get(0).points().size());
        assertEquals(12.5, series.get(0).points().get(0).value());
        assertEquals(1734000000000L, series.get(0).points().get(0).timestamp());
    }

    @Test
    void rangeQuerySendsPlainSecondTimestampsWithoutScientificNotation() throws Exception {
        AtomicReference<String> rawQuery = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/api/v1/query_range", exchange -> {
            rawQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] body = """
                    {"status":"success","data":{"resultType":"matrix","result":[]}}
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        VmQueryClient client = new VmQueryClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "/api/v1/query", "/api/v1/query_range", 5);
        client.queryRange("", "dial_test_latency", Map.of(),
                1734000000123L, 1734000120456L, 300000);

        String query = rawQuery.get();
        assertTrue(query.contains("start=1734000000.123"), query);
        assertTrue(query.contains("end=1734000120.456"), query);
        assertFalse(query.contains("E"), "不能使用科学计数法: " + query);
    }

    @Test
    void parsesPrometheusInstantResponse() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/api/v1/query", exchange -> {
            byte[] body = """
                    {"status":"success","data":{"resultType":"vector","result":[
                      {"metric":{"__name__":"cpu_usage","node":"h1","group":"prod"},"value":[1734000000,"12.5"]}
                    ]}}
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        VmQueryClient client = new VmQueryClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "/api/v1/query", "/api/v1/query_range", 5);
        List<Series> series = client.queryInstant("h1", "cpu_usage", Map.of());

        assertEquals(1, series.size());
        assertEquals("h1", series.get(0).labels().get("node"));
        assertEquals(1, series.get(0).points().size());
        assertEquals(12.5, series.get(0).points().get(0).value());
        assertEquals(1734000000000L, series.get(0).points().get(0).timestamp());
    }
}
