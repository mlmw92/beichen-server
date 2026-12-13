package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

public class RemoteWriteClient {

    private final String url;
    private final Duration timeout;
    private final PromWriteEncoder encoder = new PromWriteEncoder();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public RemoteWriteClient(String baseUrl, String writePath, int timeoutSeconds) {
        this.url = baseUrl.replaceAll("/+$", "") + writePath;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    public void write(List<Metric> metrics) {
        byte[] body = encoder.encode(metrics);
        if (body.length == 0) {
            return;
        }
        RuntimeException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            int status = -1;
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(timeout)
                        .header("Content-Type", "application/x-protobuf")
                        .header("Content-Encoding", "snappy")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build();
                HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
                status = resp.statusCode();
            } catch (Exception e) {
                last = new RuntimeException("remote_write 失败", e);
            }
            if (status / 100 == 2) {
                return;
            }
            if (status / 100 == 4) {
                throw new RuntimeException("remote_write 返回 " + status);
            }
            if (status > 0) {
                last = new RuntimeException("remote_write 返回 " + status);
            }
            if (attempt == 0) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        throw last == null ? new RuntimeException("remote_write 失败") : last;
    }
}
