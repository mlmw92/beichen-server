package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/** 时序库 Remote Write 客户端：编码为 protobuf+snappy 后 POST 写入，失败重试一次。 */
public class RemoteWriteClient {

    /** 完整写入 URL。 */
    private final String url;
    /** 单次请求超时。 */
    private final Duration timeout;
    /** 请求体编码器。 */
    private final PromWriteEncoder encoder = new PromWriteEncoder();
    /** HTTP 客户端（HTTP/1.1）。 */
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    /** 自监控收集器（可选），统计写入次数与失败次数。 */
    private volatile com.inspur.beichen.selfmon.SelfMonitor monitor;

    /** 拼接基础地址与写入路径，并设置超时（秒）。 */
    public RemoteWriteClient(String baseUrl, String writePath, int timeoutSeconds) {
        this.url = baseUrl.replaceAll("/+$", "") + writePath;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    /** 注入自监控收集器；自监控自身的周期上报应使用未注入的客户端以免自计数。 */
    public void setMonitor(com.inspur.beichen.selfmon.SelfMonitor monitor) {
        this.monitor = monitor;
    }

    /**
     * 写入一批指标：2xx 视为成功；4xx 立即失败不重试；
     * 网络异常或 5xx 等待 200ms 后重试一次，仍失败则抛出异常。
     */
    public void write(List<Metric> metrics) {
        Throwable error = null;
        try {
            doWrite(metrics);
        } catch (RuntimeException e) {
            error = e;
            throw e;
        } finally {
            com.inspur.beichen.selfmon.SelfMonitor m = monitor;
            if (m != null) {
                m.addWrite(error);
            }
        }
    }

    /** 实际执行编码与 HTTP 写入（不计入自监控）。 */
    private void doWrite(List<Metric> metrics) {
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
