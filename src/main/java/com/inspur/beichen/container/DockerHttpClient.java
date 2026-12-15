package com.inspur.beichen.container;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Docker Engine API 直连客户端：支持 tcp 地址、http(s) 地址与
 * {@code unix:///path/to/docker.sock}。错误信息不得复述 daemon 地址。
 */
final class DockerHttpClient {

    /** 单次响应体上限（32 MiB）。 */
    static final int MAX_RESP_BYTES = 32 << 20;
    /** TCP 连接超时。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * 原始 HTTP 响应。
     *
     * @param status 状态码
     * @param body   响应体字节
     */
    record Response(int status, byte[] body) {
    }

    /** 用于 tcp/http(s) 地址的 HTTP 客户端（不跟随重定向）。 */
    private final HttpClient tcp = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** 向 Docker 端点发送无请求体 HTTP 调用；unix:// 地址走本地 Unix Socket 手写协议。 */
    Response call(DockerEndpoint ep, String method, String path, Duration timeout) {
        String addr = ep.addr() == null ? "" : ep.addr().trim();
        if (addr.isEmpty()) {
            throw new DockerService.DockerProxyException("该端点没有上报 daemon 地址");
        }
        if (addr.startsWith("unix://")) {
            String socketPath = addr.substring("unix://".length());
            if (socketPath.isEmpty()) {
                throw new DockerService.DockerProxyException("该端点的 unix socket 路径为空");
            }
            return unixCall(ep, socketPath, method, path);
        }
        String base = addr.startsWith("tcp://") ? addr.substring("tcp://".length()) : addr;
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "http://" + base;
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(base + path);
        } catch (IllegalArgumentException e) {
            throw new DockerService.DockerProxyException("Docker 端点地址不合法");
        }
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            HttpResponse<byte[]> resp = tcp.send(req, HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = resp.body() == null ? new byte[0] : resp.body();
            if (body.length > MAX_RESP_BYTES) {
                throw new DockerService.DockerProxyException("读取 Docker 响应失败（连接中断或响应过大）");
            }
            return new Response(resp.statusCode(), body);
        } catch (DockerService.DockerProxyException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DockerService.DockerProxyException(dialError(ep));
        } catch (Exception e) {
            throw new DockerService.DockerProxyException(dialError(ep));
        }
    }

    /** 通过 Unix Domain Socket 发送 HTTP/1.1 请求并解析原始响应。 */
    private Response unixCall(DockerEndpoint ep, String socketPath, String method, String path) {
        try (SocketChannel ch = SocketChannel.open(UnixDomainSocketAddress.of(socketPath))) {
            String head = method + " " + path + " HTTP/1.1\r\n"
                    + "Host: docker\r\n"
                    + "Connection: close\r\n\r\n";
            ByteBuffer out = ByteBuffer.wrap(head.getBytes(StandardCharsets.ISO_8859_1));
            while (out.hasRemaining()) {
                ch.write(out);
            }
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(8192);
            while (true) {
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) {
                    break;
                }
                if (raw.size() + n > MAX_RESP_BYTES + (64 << 10)) {
                    throw new DockerService.DockerProxyException("读取 Docker 响应失败（连接中断或响应过大）");
                }
                raw.write(buf.array(), 0, n);
            }
            return parseRawResponse(raw.toByteArray());
        } catch (DockerService.DockerProxyException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerService.DockerProxyException(dialError(ep));
        }
    }

    /** 解析原始 HTTP 响应字节（状态行、头、体，支持 chunked 解码）。 */
    private static Response parseRawResponse(byte[] raw) {
        int sep = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        if (sep < 0) {
            throw new DockerService.DockerProxyException("读取 Docker 响应失败（连接中断或响应过大）");
        }
        String head = new String(raw, 0, sep, StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        if (lines.length == 0) {
            throw new DockerService.DockerProxyException("解析 Docker 响应失败：缺少状态行");
        }
        String[] parts = lines[0].split(" ");
        int status;
        try {
            status = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
        } catch (NumberFormatException e) {
            throw new DockerService.DockerProxyException("解析 Docker 响应失败：状态行不合法");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        lines[i].substring(colon + 1).trim());
            }
        }
        int bodyStart = sep + 4;
        byte[] body = java.util.Arrays.copyOfRange(raw, bodyStart, raw.length);
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = decodeChunked(body);
        }
        return new Response(status, body);
    }

    /** 解码 HTTP/1.1 chunked 响应体。 */
    private static byte[] decodeChunked(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        while (i < data.length) {
            int lineEnd = indexOf(data, i, "\r\n".getBytes(StandardCharsets.ISO_8859_1));
            if (lineEnd < 0) {
                break;
            }
            String sizeLine = new String(data, i, lineEnd - i, StandardCharsets.ISO_8859_1).trim();
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) {
                sizeLine = sizeLine.substring(0, semi);
            }
            int size;
            try {
                size = Integer.parseInt(sizeLine, 16);
            } catch (NumberFormatException e) {
                return data;
            }
            i = lineEnd + 2;
            if (size == 0) {
                break;
            }
            if (i + size > data.length) {
                size = data.length - i;
            }
            out.write(data, i, size);
            i += size;
            if (i + 2 <= data.length) {
                i += 2;
            }
        }
        return out.toByteArray();
    }

    /** 从头查找子字节序列，返回起始下标或 -1。 */
    private static int indexOf(byte[] data, byte[] needle) {
        return indexOf(data, 0, needle);
    }

    /** 从指定偏移查找子字节序列，返回起始下标或 -1。 */
    private static int indexOf(byte[] data, int from, byte[] needle) {
        outer:
        for (int i = from; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** 构造面向用户的可读连接失败提示（不回显 daemon 地址）。 */
    private static String dialError(DockerEndpoint ep) {
        String addr = ep.addr() == null ? "" : ep.addr().trim();
        if (addr.startsWith("unix://")) {
            return "无法连接 Docker 端点 " + ep.name() + "（节点 " + ep.node() + "）："
                    + "该端点用的是 unix socket，只有 Server 与 daemon 在同一台机器时才能直连。"
                    + "请在目标机器上把 daemon 暴露为 tcp://（或前面挂一个 socket 代理），或把 Server 部署到该机器上";
        }
        return "无法连接 Docker 端点 " + ep.name() + "（节点 " + ep.node() + "）："
                + "daemon 不可达或拒绝连接。请确认目标机器的 daemon 已用 tcp 方式暴露，且 Server 到该机器网络可达";
    }
}
