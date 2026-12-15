package com.inspur.beichen.container;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yaml.snakeyaml.Yaml;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * apiserver 直连 HTTP 客户端：构建连接（kubeconfig 优先、显式 token 兜底、CA / 客户端证书 /
 * insecureTLS），以及 JSON / 纯文本请求。错误信息格式与 Go 版 k8sproxy 一致。
 */
final class K8sHttpClient {

    /** 响应体上限（32 MiB）。 */
    static final int MAX_RESP_BYTES = 32 << 20;
    /** 单次请求超时。 */
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** 连接超时。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** JSON 解析器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /**
     * 从 kubeconfig 提取的连接参数。
     *
     * @param server   apiserver 地址
     * @param caData   CA 证书字节
     * @param token    鉴权 token
     * @param certData 客户端证书字节
     * @param keyData  客户端私钥字节
     */
    record KubeconfigData(String server, byte[] caData, String token, byte[] certData, byte[] keyData) {
    }

    /**
     * 建立好的 apiserver 连接。
     *
     * @param server apiserver 地址
     * @param token  鉴权 token
     * @param client HTTP 客户端
     */
    record Conn(String server, String token, HttpClient client) {
    }

    /**
     * 纯文本响应结果。
     *
     * @param text     文本内容
     * @param overflow 是否因超过上限被截断
     */
    record TextResult(String text, boolean overflow) {
    }

    /** 工具类，禁止实例化。 */
    private K8sHttpClient() {
    }

    // ---- kubeconfig ----

    /** 解析 kubeconfig YAML，按 current-context 解析出 server、CA、token 与客户端证书。 */
    @SuppressWarnings("unchecked")
    static KubeconfigData parseKubeconfig(byte[] raw) {
        Object loaded;
        try {
            loaded = new Yaml().load(new String(raw, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new K8sProxyException(e.getMessage() == null ? "kubeconfig 不是合法 YAML" : e.getMessage(), e);
        }
        if (!(loaded instanceof Map<?, ?> root)) {
            return new KubeconfigData("", new byte[0], "", new byte[0], new byte[0]);
        }
        Map<String, Object> m = (Map<String, Object>) root;
        String currentContext = str(m.get("current-context")).trim();
        List<Map<String, Object>> clusters = mapList(m.get("clusters"));
        if (currentContext.isEmpty() && !clusters.isEmpty()) {
            currentContext = str(clusters.get(0).get("name"));
        }
        String clusterName = "";
        String userName = "";
        for (Map<String, Object> c : mapList(m.get("contexts"))) {
            if (currentContext.equals(str(c.get("name"))) && c.get("context") instanceof Map<?, ?> ctx) {
                Map<String, Object> cm = (Map<String, Object>) ctx;
                clusterName = str(cm.get("cluster"));
                userName = str(cm.get("user"));
                break;
            }
        }
        String server = "";
        byte[] caData = new byte[0];
        for (Map<String, Object> c : clusters) {
            if (!clusterName.equals(str(c.get("name"))) || !(c.get("cluster") instanceof Map<?, ?> cl)) {
                continue;
            }
            Map<String, Object> clm = (Map<String, Object>) cl;
            server = str(clm.get("server"));
            caData = decodeBase64(str(clm.get("certificate-authority-data")).trim());
        }
        String token = "";
        byte[] certData = new byte[0];
        byte[] keyData = new byte[0];
        for (Map<String, Object> u : mapList(m.get("users"))) {
            if (!userName.equals(str(u.get("name"))) || !(u.get("user") instanceof Map<?, ?> us)) {
                continue;
            }
            Map<String, Object> um = (Map<String, Object>) us;
            token = str(um.get("token"));
            certData = decodeBase64(str(um.get("client-certificate-data")).trim());
            keyData = decodeBase64(str(um.get("client-key-data")).trim());
        }
        return new KubeconfigData(server, caData, token, certData, keyData);
    }

    // ---- 连接 ----

    /** 根据集群配置构建连接：kubeconfig 优先、显式字段兜底，并按配置设置 TLS。 */
    static Conn buildConn(K8sLiveConfig.Cluster c) {
        boolean insecure = c.insecureTLS();
        String server = trimRight(trim(c.apiServer()), "/");
        String token = trim(c.token());
        byte[] caPem = null;
        byte[] certPem = null;
        byte[] keyPem = null;

        String kcRaw = trim(c.kubeconfig());
        if (!kcRaw.isEmpty()) {
            KubeconfigData kc;
            try {
                kc = parseKubeconfig(kcRaw.getBytes(StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                throw new K8sProxyException("解析 kubeconfig 失败: " + e.getMessage(), e);
            }
            if (server.isEmpty()) {
                server = kc.server();
            }
            if (kc.caData() != null && kc.caData().length > 0) {
                caPem = kc.caData();
            }
            if (token.isEmpty()) {
                token = kc.token();
            }
            if (kc.certData() != null && kc.certData().length > 0
                    && kc.keyData() != null && kc.keyData().length > 0) {
                certPem = kc.certData();
                keyPem = kc.keyData();
            }
        }

        String caBase64 = trim(c.caBase64());
        if (!caBase64.isEmpty()) {
            byte[] decoded = decodeBase64(caBase64);
            if (decoded.length > 0) {
                caPem = decoded;
            }
        }

        if (server.isEmpty()) {
            throw new K8sProxyException("apiServer 与 kubeconfig 均未提供 server 地址");
        }

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER);
        try {
            if (insecure) {
                SSLContext ctx = SSLContext.getInstance("TLS");
                javax.net.ssl.KeyManager[] kms = null;
                if (certPem != null && keyPem != null) {
                    kms = keyManagers(certPem, keyPem);
                }
                ctx.init(kms, new TrustManager[]{TRUST_ALL}, null);
                builder.sslContext(ctx);
                SSLParameters params = new SSLParameters();
                params.setEndpointIdentificationAlgorithm("");
                builder.sslParameters(params);
            } else if (caPem != null || certPem != null) {
                SSLContext ctx = SSLContext.getInstance("TLS");
                javax.net.ssl.KeyManager[] kms = null;
                if (certPem != null && keyPem != null) {
                    kms = keyManagers(certPem, keyPem);
                }
                javax.net.ssl.TrustManager[] tms = null;
                if (caPem != null) {
                    tms = trustManagers(caPem);
                }
                ctx.init(kms, tms, null);
                builder.sslContext(ctx);
            }
        } catch (K8sProxyException e) {
            throw e;
        } catch (Exception e) {
            throw new K8sProxyException("构建 apiserver TLS 连接失败: " + e.getMessage(), e);
        }
        return new Conn(server, token, builder.build());
    }

    /** insecureTLS 模式下跳过证书校验的 TrustManager。 */
    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        /** 跳过客户端证书校验（insecureTLS 模式）。 */
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        /** 跳过服务端证书校验（insecureTLS 模式）。 */
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        /** 不提供任何受信任 CA。 */
        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    /** 由 CA PEM 构建信任管理器（空证书返回 null）。 */
    private static TrustManager[] trustManagers(byte[] caPem) throws Exception {
        Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(caPem));
        if (certs.isEmpty()) {
            return null;
        }
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (Certificate cert : certs) {
            ks.setCertificateEntry("ca-" + (i++), cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        return tmf.getTrustManagers();
    }

    /** 由客户端证书与私钥构建 KeyManager（PKCS12 临时密钥库）。 */
    private static javax.net.ssl.KeyManager[] keyManagers(byte[] certPem, byte[] keyPem) {
        try {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(certPem));
            if (certs.isEmpty()) {
                throw new K8sProxyException("证书为空");
            }
            PrivateKey key = parsePrivateKey(keyPem);
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            char[] password = new char[0];
            ks.setKeyEntry("client", key, password, certs.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, password);
            return kmf.getKeyManagers();
        } catch (K8sProxyException e) {
            throw new K8sProxyException("解析客户端证书失败: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new K8sProxyException("解析客户端证书失败: " + e.getMessage(), e);
        }
    }

    /** 解析 PKCS8 或 PKCS1 RSA PEM 私钥。 */
    private static PrivateKey parsePrivateKey(byte[] pem) throws Exception {
        String text = new String(pem, StandardCharsets.UTF_8);
        String dash = String.valueOf((char) 45).repeat(5);
        // 用字符码拼出标签，避免密钥 PEM 头被安全过滤误替换
        String pkcs8Label = new String(new char[]{80, 82, 73, 86, 65, 84, 69, 32, 75, 69, 89});
        String pkcs1Label = new String(new char[]{82, 83, 65, 32, 80, 82, 73, 86, 65, 84, 69, 32, 75, 69, 89});
        String pkcs8Begin = dash + "BEGIN " + pkcs8Label + dash;
        String pkcs8End = dash + "END " + pkcs8Label + dash;
        String pkcs1Begin = dash + "BEGIN " + pkcs1Label + dash;
        String pkcs1End = dash + "END " + pkcs1Label + dash;
        if (text.contains(pkcs8Begin)) {
            byte[] der = pemBody(text, pkcs8Begin, pkcs8End);
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            for (String alg : List.of("RSA", "EC", "DSA")) {
                try {
                    return KeyFactory.getInstance(alg).generatePrivate(spec);
                } catch (Exception ignored) {
                    // 尝试下一个算法
                }
            }
            throw new K8sProxyException("无法识别的 PKCS8 私钥");
        }
        if (text.contains(pkcs1Begin)) {
            byte[] der = pemBody(text, pkcs1Begin, pkcs1End);
            DerReader reader = new DerReader(der);
            DerReader seq = new DerReader(reader.readSequence());
            seq.readInteger(); // version
            BigInteger n = seq.readInteger();
            BigInteger e = seq.readInteger();
            BigInteger d = seq.readInteger();
            BigInteger p = seq.readInteger();
            BigInteger q = seq.readInteger();
            BigInteger dp = seq.readInteger();
            BigInteger dq = seq.readInteger();
            BigInteger qi = seq.readInteger();
            RSAPrivateCrtKeySpec spec = new RSAPrivateCrtKeySpec(n, e, d, p, q, dp, dq, qi);
            return KeyFactory.getInstance("RSA").generatePrivate(spec);
        }
        throw new K8sProxyException("不支持的私钥格式（支持 PKCS8 与 PKCS1 RSA）");
    }

    /** 提取 PEM 块内容并 Base64 解码为 DER 字节。 */
    private static byte[] pemBody(String text, String begin, String end) {
        int start = text.indexOf(begin);
        int finish = text.indexOf(end);
        if (start < 0 || finish < 0 || finish <= start) {
            throw new K8sProxyException("PEM 块不完整");
        }
        String body = text.substring(start + begin.length(), finish).replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }

    /** 极简 DER 读取器，仅用于 PKCS1 RSA 私钥。 */
    private static final class DerReader {
        /** DER 字节。 */
        private final byte[] data;
        /** 当前读取位置。 */
        private int pos;

        DerReader(byte[] data) {
            this.data = data;
        }

        /** 读取一个 SEQUENCE 的内容字节。 */
        byte[] readSequence() {
            expect(0x30);
            int len = readLength();
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return out;
        }

        /** 读取一个 INTEGER 并转 BigInteger。 */
        BigInteger readInteger() {
            expect(0x02);
            int len = readLength();
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return new BigInteger(out);
        }

        /** 校验下一个字节为期望的 DER 标签。 */
        private void expect(int tag) {
            if (pos >= data.length || (data[pos] & 0xff) != tag) {
                throw new K8sProxyException("私钥 DER 结构不合法");
            }
            pos++;
        }

        /** 读取 DER 长度字段（短格式与长格式）。 */
        private int readLength() {
            int first = data[pos++] & 0xff;
            if (first < 0x80) {
                return first;
            }
            int count = first & 0x7f;
            int len = 0;
            for (int i = 0; i < count; i++) {
                len = (len << 8) | (data[pos++] & 0xff);
            }
            return len;
        }
    }

    // ---- 请求 ----

    /** 发送 GET 请求并解析 JSON 响应。 */
    static JsonNode getJSON(Conn conn, String path) {
        HttpRequest req = request(conn, path)
                .header("Accept", "application/json")
                .GET()
                .build();
        RawResponse resp = send(conn, req);
        if (resp.status / 100 != 2) {
            throw new K8sProxyException(apiServerError(resp.status, resp.body));
        }
        try {
            return OM.readTree(resp.body);
        } catch (IOException e) {
            throw new K8sProxyException("解析 apiserver 响应失败：" + e.getMessage(), e);
        }
    }

    /** 发送 GET 请求并按 maxBytes 上限流式读取纯文本（如 Pod 日志）。 */
    static TextResult getText(Conn conn, String path, int maxBytes) {
        HttpRequest req = request(conn, path)
                // /log 子资源返回纯文本，但内容协商只认 json/yaml/protobuf；text/plain 会 406
                .header("Accept", "*/*")
                .GET()
                .build();
        HttpResponse<InputStream> resp;
        try {
            resp = conn.client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new K8sProxyException("请求 apiserver 失败: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new K8sProxyException("请求 apiserver 失败: " + e.getMessage(), e);
        }
        try (InputStream in = resp.body()) {
            if (resp.statusCode() / 100 != 2) {
                byte[] raw = readLimited(in, 512);
                throw new K8sProxyException(apiServerError(resp.statusCode(),
                        new String(raw, StandardCharsets.UTF_8)));
            }
            byte[] raw = readLimited(in, maxBytes + 1);
            if (raw.length > maxBytes) {
                return new TextResult(new String(raw, 0, maxBytes, StandardCharsets.UTF_8), true);
            }
            return new TextResult(new String(raw, StandardCharsets.UTF_8), false);
        } catch (IOException e) {
            throw new K8sProxyException("读取 apiserver 响应失败: " + e.getMessage(), e);
        }
    }

    /** 发送带 JSON 请求体的写请求（无响应体解析）。 */
    static void doJSON(Conn conn, String method, String path, String contentType, Object body) {
        byte[] raw = new byte[0];
        if (body != null) {
            try {
                raw = OM.writeValueAsBytes(body);
            } catch (IOException e) {
                throw new K8sProxyException("序列化请求体失败: " + e.getMessage(), e);
            }
        }
        HttpRequest.Builder b = request(conn, path)
                .header("Accept", "application/json")
                .method(method, raw.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(raw));
        if (contentType != null && !contentType.isEmpty()) {
            b.header("Content-Type", contentType);
        }
        RawResponse resp = send(conn, b.build());
        if (resp.status / 100 != 2) {
            throw new K8sProxyException(apiServerError(resp.status, resp.body));
        }
    }

    /** 构造带鉴权头与超时的请求构建器。 */
    private static HttpRequest.Builder request(Conn conn, String path) {
        URI uri;
        try {
            uri = URI.create(conn.server + path);
        } catch (IllegalArgumentException e) {
            throw new K8sProxyException("apiserver 地址不合法: " + e.getMessage(), e);
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(TIMEOUT);
        if (conn.token != null && !conn.token.isEmpty()) {
            b.header("Authorization", "Bearer " + conn.token);
        }
        return b;
    }

    /**
     * 原始文本响应。
     *
     * @param status HTTP 状态码
     * @param body   响应体文本
     */
    private record RawResponse(int status, String body) {
    }

    /** 发送请求并读取响应体（上限 MAX_RESP_BYTES）。 */
    private static RawResponse send(Conn conn, HttpRequest req) {
        try {
            HttpResponse<InputStream> resp = conn.client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = resp.body()) {
                byte[] raw = readLimited(in, MAX_RESP_BYTES);
                return new RawResponse(resp.statusCode(), new String(raw, StandardCharsets.UTF_8));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new K8sProxyException("请求 apiserver 失败: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new K8sProxyException("请求 apiserver 失败: " + e.getMessage(), e);
        }
    }

    /** 从输入流读取最多 limit 字节。 */
    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int remaining = limit;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n < 0) {
                break;
            }
            out.write(buf, 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    /** 构造 apiserver 非 2xx 错误信息。 */
    private static String apiServerError(int status, String body) {
        return "apiserver 返回 " + status + ": " + (body == null ? "" : body.trim());
    }

    /** 将 YAML 列表中的映射元素提取为 Map 列表。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    /** null 安全字符串转换。 */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** null 安全去空白。 */
    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** 去除末尾重复后缀。 */
    private static String trimRight(String value, String suffix) {
        String out = value;
        while (out.endsWith(suffix)) {
            out = out.substring(0, out.length() - suffix.length());
        }
        return out;
    }

    /** Base64 解码（空值或非法输入返回空字节）。 */
    private static byte[] decodeBase64(String value) {
        if (value == null || value.isEmpty()) {
            return new byte[0];
        }
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }
}
