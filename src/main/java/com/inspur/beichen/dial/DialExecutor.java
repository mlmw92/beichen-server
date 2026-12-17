package com.inspur.beichen.dial;

import com.inspur.beichen.ingest.Metric;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyStore;
import java.security.cert.CertPathValidatorException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 拨测执行器：按任务类型发起 HTTP / HTTPS / TCP / ICMP 探测。
 *
 * <p>HTTPS 与 Go 版语义一致：签发链、主机名和「未来生效」必须通过校验，
 * 仅放行已过期证书以便读取到期时间并把任务判为异常（错误原因「SSL 证书已过期」）。</p>
 */
public class DialExecutor {

    /** ICMP 探测抽象，便于测试注入。 */
    @FunctionalInterface
    public interface IcmpProbe {
        /** 返回往返耗时（毫秒）；失败时抛出异常。 */
        long probeMillis(String host, long timeoutMillis) throws Exception;
    }

    /** ICMP 探测器。 */
    private final IcmpProbe icmpProbe;
    /** HTTP 客户端（允许已过期证书）。 */
    private final HttpClient httpClient;

    /** 创建默认 DialExecutor 实例。 */
    public DialExecutor() {
        this(DialExecutor::probeIcmp);
    }

    /** 创建 DialExecutor 实例，接收IcmpProbe。 */
    public DialExecutor(IcmpProbe icmpProbe) {
        this.icmpProbe = icmpProbe == null ? DialExecutor::probeIcmp : icmpProbe;
        this.httpClient = buildHttpClient();
    }

    /** 按任务类型分发探测；未知类型返回失败结果。 */
    public DialResult run(DialTask task) {
        String type = task.type() == null ? "" : task.type();
        return switch (type) {
            case DialTask.TYPE_HTTP, DialTask.TYPE_HTTPS -> dialHttp(task);
            case DialTask.TYPE_TCP -> dialTcp(task);
            case DialTask.TYPE_ICMP -> dialIcmp(task);
            default -> DialResult.down(task.id(), 0, "不支持的探测类型: " + type);
        };
    }

    /** HTTP/HTTPS 探测：2xx/3xx 视为成功；HTTPS 额外校验证书主机名与到期时间。 */
    private DialResult dialHttp(DialTask task) {
        int timeoutSeconds = task.timeout() <= 0 ? 10 : task.timeout();
        String scheme = task.type() == null || task.type().isEmpty() ? "http" : task.type();
        String rawTarget = task.target();
        String url = rawTarget.contains("://") ? rawTarget : scheme + "://" + rawTarget;
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return DialResult.down(task.id(), 0, "无效的目标地址: " + e.getMessage());
        }
        long start = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .GET()
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            int status = response.statusCode();
            boolean up = status >= 200 && status < 400;
            String error = "";
            if (!up) {
                error = httpStatusText(status);
            }
            DialResult result = new DialResult(task.id(), up, DialResult.round2(latency),
                    0, 0, status, error);

            if (DialTask.TYPE_HTTPS.equals(scheme)) {
                SSLSession session = response.sslSession().orElse(null);
                if (session == null) {
                    return new DialResult(task.id(), false, DialResult.round2(latency),
                            0, 0, status, "TLS 会话不可用");
                }
                Certificate[] peer;
                try {
                    peer = session.getPeerCertificates();
                } catch (IOException e) {
                    peer = new Certificate[0];
                }
                if (peer.length == 0 || !(peer[0] instanceof X509Certificate leaf)) {
                    return new DialResult(task.id(), false, DialResult.round2(latency),
                            0, 0, status, "TLS 证书不可用");
                }
                String host = uri.getHost();
                if (host == null || !hostnameMatches(leaf, host)) {
                    return new DialResult(task.id(), false, DialResult.round2(latency),
                            0, 0, status, "SSL 主机名校验失败");
                }
                Instant now = Instant.now();
                double days = Duration.between(now, leaf.getNotAfter().toInstant()).toMillis()
                        / 86_400_000.0;
                double rounded = DialResult.round2(days);
                if (days < 0 && rounded == 0) {
                    rounded = -0.01;
                }
                long notAfter = leaf.getNotAfter().getTime();
                boolean certUp = up;
                String certError = error;
                if (days < 0) {
                    certUp = false;
                    certError = "SSL 证书已过期";
                }
                return new DialResult(task.id(), certUp, DialResult.round2(latency),
                        rounded, notAfter, status, certError);
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            return DialResult.down(task.id(), latency, "探测被中断");
        } catch (Exception e) {
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            return DialResult.down(task.id(), latency, errorMessage(e));
        }
    }

    /** TCP 探测：解析 host:port 并建立连接测延迟。 */
    private DialResult dialTcp(DialTask task) {
        int timeoutSeconds = task.timeout() <= 0 ? 5 : task.timeout();
        String target = task.target();
        int idx = target.lastIndexOf(':');
        if (idx <= 0 || idx == target.length() - 1) {
            return DialResult.down(task.id(), 0, "TCP 目标格式应为 host:port");
        }
        String host = target.substring(0, idx);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port;
        try {
            port = Integer.parseInt(target.substring(idx + 1));
        } catch (NumberFormatException e) {
            return DialResult.down(task.id(), 0, "无效的端口: " + target.substring(idx + 1));
        }
        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port),
                    (int) Math.max(1, timeoutSeconds * 1000L));
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            return DialResult.up(task.id(), latency);
        } catch (Exception e) {
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            return DialResult.down(task.id(), latency, errorMessage(e));
        }
    }

    /** ICMP 探测：调用注入的探测器并计算延迟。 */
    private DialResult dialIcmp(DialTask task) {
        int timeoutSeconds = task.timeout() <= 0 ? 5 : task.timeout();
        long timeoutMillis = timeoutSeconds * 1000L;
        long start = System.nanoTime();
        try {
            long millis = icmpProbe.probeMillis(task.target(), timeoutMillis);
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            if (millis > 0) {
                latency = millis;
            }
            return DialResult.up(task.id(), latency);
        } catch (Exception e) {
            double latency = (System.nanoTime() - start) / 1_000_000.0;
            return DialResult.down(task.id(), latency, errorMessage(e));
        }
    }

    /** 默认 ICMP 探测实现（基于 InetAddress.isReachable）。 */
    private static long probeIcmp(String host, long timeoutMillis) throws Exception {
        InetAddress address;
        try {
            address = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(errorMessage(e), e);
        }
        long start = System.nanoTime();
        try {
            if (!address.isReachable((int) Math.max(1, timeoutMillis))) {
                throw new IllegalStateException("ICMP 探测超时");
            }
        } catch (IOException | SecurityException e) {
            throw new IllegalStateException("ICMP 探测不可执行: " + errorMessage(e), e);
        }
        return (System.nanoTime() - start) / 1_000_000L;
    }

    /**
     * 构建允许已过期证书、不跟随重定向的 HTTP 客户端。
     *
     * <p>刻意不设置 {@code connectTimeout}：它会对所有任务统一生效，且此前硬编码为 5 秒，
     * 导致任务配置了 10 秒超时却在 5 秒连接超时后就被判失败。单次探测的总超时（含建连与 TLS 握手）
     * 统一由 {@link HttpRequest#timeout(Duration)} 按任务自身的 {@code timeout} 控制。</p>
     */
    private static HttpClient buildHttpClient() {
        try {
            SSLContext context = sslContextAllowingExpiredCerts();
            javax.net.ssl.SSLParameters params = context.getDefaultSSLParameters();
            params.setEndpointIdentificationAlgorithm(null);
            return HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .sslContext(context)
                    .sslParameters(params)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("初始化 HTTPS 拨测客户端失败", e);
        }
    }

    /** 默认 PKIX 校验，但仅在证书「已过期」时放行，其他错误（链、未来生效等）照常拒绝。 */
    private static SSLContext sslContextAllowingExpiredCerts() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        X509TrustManager base = null;
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x) {
                base = x;
                break;
            }
        }
        if (base == null) {
            throw new IllegalStateException("找不到默认 X509TrustManager");
        }
        X509TrustManager finalBase = base;
        X509TrustManager lenient = new X509TrustManager() {
            /** 不支持客户端证书校验，直接抛出异常。 */
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("客户端证书校验不支持");
            }

            /** 校验服务端证书：仅在叶证书已过期时放行，其余错误继续上抛。 */
            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("对端未提供证书");
                }
                try {
                    finalBase.checkServerTrusted(chain, authType);
                } catch (CertificateException e) {
                    if (!isExpiredOnly(chain, e)) {
                        throw e;
                    }
                }
            }

            /** 沿用系统默认信任管理器的受信任 CA 列表。 */
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return finalBase.getAcceptedIssuers();
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{lenient}, null);
        return context;
    }

    /**
     * 校验证书是否匹配目标主机名：IP 地址匹配 iPAddress SAN，域名匹配 dNSName SAN（支持单级通配符），
     * SAN 缺失时回退 CN（兼容旧证书）。与 Go 版 crypto/x509 主机名校验语义一致。
     */
    static boolean hostnameMatches(X509Certificate cert, String host) {
        if (cert == null || host == null || host.isBlank()) {
            return false;
        }
        String target = host.trim().toLowerCase(Locale.ROOT);
        if (target.endsWith(".")) {
            target = target.substring(0, target.length() - 1);
        }
        boolean targetIsIp = isIpLiteral(target);
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null && !sans.isEmpty()) {
                for (List<?> san : sans) {
                    if (san == null || san.size() < 2 || !(san.get(0) instanceof Integer type)) {
                        continue;
                    }
                    String value = san.get(1) == null ? "" : String.valueOf(san.get(1)).trim();
                    if (targetIsIp && type == 7) {
                        if (sameIp(value, target)) {
                            return true;
                        }
                    } else if (!targetIsIp && type == 2) {
                        if (dnsNameMatches(value.toLowerCase(Locale.ROOT), target)) {
                            return true;
                        }
                    }
                }
                return false;
            }
        } catch (CertificateParsingException e) {
            return false;
        }
        // 无 SAN 的旧证书回退 CN
        String cn = commonName(cert);
        return cn != null && !isIpLiteral(cn.toLowerCase(Locale.ROOT))
                && dnsNameMatches(cn.toLowerCase(Locale.ROOT), target);
    }

    /** 判断主机名是否形如 IP 字面量（IPv4 或含冒号的 IPv6）。 */
    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String h = host;
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.indexOf(':') >= 0) {
            return true;
        }
        return h.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    /** 比较两个 IP 字面量是否等价（兼容 IPv6 不同缩写形式）。 */
    private static boolean sameIp(String a, String b) {
        String x = stripBrackets(a.trim());
        String y = stripBrackets(b.trim());
        if (x.equalsIgnoreCase(y)) {
            return true;
        }
        try {
            return java.util.Arrays.equals(
                    InetAddress.getByName(x).getAddress(),
                    InetAddress.getByName(y).getAddress());
        } catch (Exception e) {
            return false;
        }
    }

    /** 去掉 IPv6 字面量两侧方括号。 */
    private static String stripBrackets(String s) {
        return s.startsWith("[") && s.endsWith("]") ? s.substring(1, s.length() - 1) : s;
    }

    /** 域名匹配：精确匹配或单级通配符（*.example.com 只匹配一层子域）。 */
    private static boolean dnsNameMatches(String pattern, String host) {
        if (pattern == null || pattern.isEmpty()) {
            return false;
        }
        if (pattern.startsWith("*.")) {
            String suffix = pattern.substring(1);
            if (!host.endsWith(suffix)) {
                return false;
            }
            String prefix = host.substring(0, host.length() - suffix.length());
            return !prefix.isEmpty() && prefix.indexOf('.') < 0;
        }
        return pattern.equals(host);
    }

    /** 从证书主题 DN 中提取 CN（取最后一个 CN）。 */
    private static String commonName(X509Certificate cert) {
        try {
            LdapName name = new LdapName(cert.getSubjectX500Principal().getName());
            String cn = null;
            for (Rdn rdn : name.getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType())) {
                    cn = String.valueOf(rdn.getValue());
                }
            }
            return cn;
        } catch (InvalidNameException | RuntimeException e) {
            return null;
        }
    }

    /** 判断校验失败是否仅由叶证书已过期引起（链上其他证书仍在有效期内）。 */
    private static boolean isExpiredOnly(X509Certificate[] chain, CertificateException error) {
        boolean expiredCause = false;
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof CertificateExpiredException) {
                expiredCause = true;
                break;
            }
            if (cur instanceof CertPathValidatorException cpv
                    && cpv.getReason() == CertPathValidatorException.BasicReason.EXPIRED) {
                expiredCause = true;
                break;
            }
            cur = cur.getCause();
        }
        if (!expiredCause) {
            return false;
        }
        Instant now = Instant.now();
        X509Certificate leaf = chain[0];
        if (now.isBefore(leaf.getNotBefore().toInstant()) || !now.isAfter(leaf.getNotAfter().toInstant())) {
            return false;
        }
        for (int i = 1; i < chain.length; i++) {
            Instant notBefore = chain[i].getNotBefore().toInstant();
            Instant notAfter = chain[i].getNotAfter().toInstant();
            if (now.isBefore(notBefore) || now.isAfter(notAfter)) {
                return false;
            }
        }
        return true;
    }

    /** 提取异常可读信息。 */
    private static String errorMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.toString() : message;
    }

    /** HTTP 状态码转标准原因短语。 */
    private static String httpStatusText(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 402 -> "Payment Required";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 406 -> "Not Acceptable";
            case 407 -> "Proxy Authentication Required";
            case 408 -> "Request Timeout";
            case 409 -> "Conflict";
            case 410 -> "Gone";
            case 411 -> "Length Required";
            case 412 -> "Precondition Failed";
            case 413 -> "Request Entity Too Large";
            case 414 -> "Request URI Too Long";
            case 415 -> "Unsupported Media Type";
            case 416 -> "Requested Range Not Satisfiable";
            case 417 -> "Expectation Failed";
            case 418 -> "I'm a teapot";
            case 422 -> "Unprocessable Entity";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            case 505 -> "HTTP Version Not Supported";
            default -> "HTTP " + status;
        };
    }

    /** 拨测结果转时序指标：dial_test_up / dial_test_latency，HTTPS 解析到证书时附 dial_test_cert_expiry。 */
    public static List<Metric> resultToMetrics(DialResult result, DialTask task, long now) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("name", task.name());
        labels.put("type", task.type());
        labels.put("target", task.target());
        List<Metric> out = new ArrayList<>();
        out.add(metric("dial_test_up", labels, result.up() ? 1.0 : 0.0, now));
        out.add(metric("dial_test_latency", labels, DialResult.round2(result.latency()), now));
        if (DialTask.TYPE_HTTPS.equals(task.type()) && result.certNotAfter() != 0) {
            out.add(metric("dial_test_cert_expiry", labels, DialResult.round2(result.certExpiry()), now));
        }
        return out;
    }

    /** 构造拨测指标（node 为空，标签复制）。 */
    private static Metric metric(String name, Map<String, String> labels, double value, long now) {
        Metric m = new Metric();
        m.node = "";
        m.name = name;
        m.labels = new LinkedHashMap<>(labels);
        m.value = value;
        m.timestamp = now;
        return m;
    }
}
