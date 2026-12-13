package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RemoteWriteClientTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void postsSnappyProtobufToWritePath() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> encoding = new AtomicReference<>();
        AtomicInteger bodyLength = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/api/v1/write", exchange -> {
            hits.incrementAndGet();
            encoding.set(exchange.getRequestHeaders().getFirst("Content-Encoding"));
            bodyLength.set(exchange.getRequestBody().readAllBytes().length);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        Metric m = new Metric();
        m.node = "h1";
        m.name = "cpu_usage";
        m.value = 1;
        m.timestamp = 1;
        new RemoteWriteClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "/api/v1/write", 5).write(List.of(m));

        assertEquals(1, hits.get());
        assertEquals("snappy", encoding.get());
        assertTrue(bodyLength.get() > 0);
    }

    @Test
    void doesNotRetryOn4xx() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/api/v1/write", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        server.start();

        Metric m = new Metric();
        m.node = "h1";
        m.name = "cpu_usage";
        m.value = 1;
        m.timestamp = 1;
        RemoteWriteClient client = new RemoteWriteClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "/api/v1/write", 5);
        assertThrows(RuntimeException.class, () -> client.write(List.of(m)));
        assertEquals(1, hits.get());
    }
}
