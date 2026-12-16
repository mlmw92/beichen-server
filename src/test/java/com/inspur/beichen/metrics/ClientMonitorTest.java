package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;
import com.inspur.beichen.selfmon.SelfMonitor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 时序库客户端：读写成功与失败计入自监控。 */
class ClientMonitorTest {

    @Test
    void remoteWriteAndQueryCountSuccessAndFailures() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/badwrite") || path.equals("/badquery")) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            byte[] body = path.startsWith("/query")
                    ? "{\"status\":\"success\",\"data\":{\"result\":[]}}".getBytes(StandardCharsets.UTF_8)
                    : new byte[0];
            exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SelfMonitor monitor = new SelfMonitor("v", "n", System::currentTimeMillis);
            Metric m = new Metric();
            m.node = "n1";
            m.name = "cpu_usage";
            m.labels = Map.of();
            m.value = 1.5;
            m.timestamp = 1_700_000_000_000L;

            RemoteWriteClient writer = new RemoteWriteClient(base, "/write", 2);
            writer.setMonitor(monitor);
            writer.write(List.of(m));

            VmQueryClient vm = new VmQueryClient(base, "/query", "/query_range", 2);
            vm.setMonitor(monitor);
            vm.queryExpr("up");
            vm.queryInstant("n1", "cpu_usage", Map.of());

            SelfMonitor.Snapshot ok = monitor.snapshot();
            assertEquals(1, ok.tsdb.writeTotal);
            assertEquals(0, ok.tsdb.writeErrors);
            assertEquals(2, ok.tsdb.queryTotal);
            assertEquals(0, ok.tsdb.queryErrors);

            RemoteWriteClient badWriter = new RemoteWriteClient(base, "/badwrite", 2);
            badWriter.setMonitor(monitor);
            assertThrows(RuntimeException.class, () -> badWriter.write(List.of(m)));

            VmQueryClient badVm = new VmQueryClient(base, "/badquery", "/badquery", 2);
            badVm.setMonitor(monitor);
            assertThrows(RuntimeException.class, () -> badVm.queryExpr("up"));

            SelfMonitor.Snapshot failed = monitor.snapshot();
            assertEquals(2, failed.tsdb.writeTotal);
            assertEquals(1, failed.tsdb.writeErrors);
            assertEquals(3, failed.tsdb.queryTotal);
            assertEquals(1, failed.tsdb.queryErrors);
        } finally {
            server.stop(0);
        }
    }
}
