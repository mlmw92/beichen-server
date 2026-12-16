package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.screen.ScreenConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务器（数据中心）所在地自动探测：
 * 优先级 ① 公网出口服务「地理直出」；② 公网出口 IP 经内置 ip2region 解析；
 * ③ 本机网卡公网 IP 解析；全部失败回退默认「北京」。结果惰性计算并缓存。
 */
public class ServerLocationDetector {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(ServerLocationDetector.class);
    /** 默认服务器所在地。 */
    public static final String DEFAULT_PROVINCE = "北京";
    /** ipip.net 地理直出匹配：来自于：上海市 电信 / 来自于：内蒙古自治区 ... */
    public static final Pattern IPIP_GEO_PATTERN =
            Pattern.compile("来自于[:：][^\\n]*?([\\p{IsHan}]+省|[\\p{IsHan}]+市|[\\p{IsHan}]*自治区)");
    /** IPv4 地址提取正则。 */
    private static final Pattern IPV4_PATTERN =
            Pattern.compile("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    /** 省级行政区完整写法到简称的规范映射。 */
    private static final Map<String, String> PROVINCE_CANONICAL = Map.ofEntries(
            Map.entry("北京市", "北京"), Map.entry("上海市", "上海"), Map.entry("天津市", "天津"),
            Map.entry("重庆市", "重庆"), Map.entry("河北省", "河北"), Map.entry("山西省", "山西"),
            Map.entry("辽宁省", "辽宁"), Map.entry("吉林省", "吉林"), Map.entry("黑龙江省", "黑龙江"),
            Map.entry("江苏省", "江苏"), Map.entry("浙江省", "浙江"), Map.entry("安徽省", "安徽"),
            Map.entry("福建省", "福建"), Map.entry("江西省", "江西"), Map.entry("山东省", "山东"),
            Map.entry("河南省", "河南"), Map.entry("湖北省", "湖北"), Map.entry("湖南省", "湖南"),
            Map.entry("广东省", "广东"), Map.entry("海南省", "海南"), Map.entry("四川省", "四川"),
            Map.entry("贵州省", "贵州"), Map.entry("云南省", "云南"), Map.entry("陕西省", "陕西"),
            Map.entry("甘肃省", "甘肃"), Map.entry("青海省", "青海"), Map.entry("台湾省", "台湾"),
            Map.entry("内蒙古自治区", "内蒙古"), Map.entry("广西壮族自治区", "广西"),
            Map.entry("宁夏回族自治区", "宁夏"), Map.entry("新疆维吾尔自治区", "新疆"),
            Map.entry("西藏自治区", "西藏"), Map.entry("香港", "香港"), Map.entry("澳门", "澳门"));
    /** 出口识别服务列表（按优先级排列）。 */
    private static final List<EgressService> DEFAULT_SERVICES = List.of(
            new EgressService("https://myip.ipip.net", IPIP_GEO_PATTERN),
            new EgressService("https://ip.3322.net", null),
            new EgressService("https://ip.sb", null),
            new EgressService("https://api.ipify.org", null),
            new EgressService("https://ifconfig.me/ip", null));
    /** 共享 HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** 出口识别服务定义。 */
    public record EgressService(String url, Pattern geoFrom) {
    }

    /** 地理库（用于解析出口 IP 所属省份）。 */
    private final GeoDb geo;
    /** 出口识别服务列表。 */
    private final List<EgressService> services;
    /** 获取服务响应文本的函数（测试可替换）。 */
    private final Function<String, String> fetcher;
    /** 本机公网 IP 来源（测试可替换）。 */
    private final Supplier<List<String>> localIps;
    /** 探测结果缓存。 */
    private volatile String cached;

    /** 使用真实网络探测与默认服务列表创建探测器。 */
    public ServerLocationDetector(GeoDb geo) {
        this(geo, DEFAULT_SERVICES, ServerLocationDetector::fetchText,
                ServerLocationDetector::localPublicIps);
    }

    /** 指定服务列表、响应获取函数与本机 IP 来源创建探测器（便于测试）。 */
    public ServerLocationDetector(GeoDb geo, List<EgressService> services,
                                  Function<String, String> fetcher,
                                  Supplier<List<String>> localIps) {
        this.geo = geo;
        this.services = services == null ? List.of() : services;
        this.fetcher = fetcher == null ? url -> "" : fetcher;
        this.localIps = localIps == null ? List::of : localIps;
    }

    /** 返回服务器所在省级行政区；首次调用时探测并缓存，失败回退默认「北京」。 */
    public String province() {
        String cachedValue = cached;
        if (cachedValue != null) {
            return cachedValue;
        }
        synchronized (this) {
            if (cached != null) {
                return cached;
            }
            String detected = detect();
            cached = detected;
            return detected;
        }
    }

    /** 执行一次所在地探测。 */
    private String detect() {
        List<Future<Result>> futures = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, services.size()));
        try {
            for (EgressService svc : services) {
                futures.add(pool.submit(() -> queryService(svc)));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            List<String> ips = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                Result r;
                try {
                    r = futures.get(i).get(remaining, TimeUnit.NANOSECONDS);
                } catch (Exception e) {
                    continue;
                }
                if (r != null && r.province != null && !r.province.isEmpty()) {
                    LOG.info("自动探测到服务器所在地(服务直出): province={}", r.province);
                    return r.province;
                }
                if (r != null && r.ip != null && !r.ip.isEmpty()) {
                    ips.add(r.ip);
                }
            }
            for (String ip : ips) {
                String p = resolveProvince(ip);
                if (!p.isEmpty()) {
                    LOG.info("自动探测到服务器所在地(出口IP解析): ip={}, province={}", ip, p);
                    return p;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        List<String> local = localIps.get();
        if (local != null) {
            for (String ip : local) {
                String p = resolveProvince(ip);
                if (!p.isEmpty()) {
                    LOG.info("自动探测到服务器所在地(本机网卡): ip={}, province={}", ip, p);
                    return p;
                }
            }
        }
        LOG.warn("无法自动探测服务器所在地，已回退默认；如需指定请在 screen 配置中设置 deployLocation: default={}",
                DEFAULT_PROVINCE);
        return DEFAULT_PROVINCE;
    }

    /** 请求单个出口识别服务并解析结果。 */
    private Result queryService(EgressService svc) {
        String body;
        try {
            body = fetcher.apply(svc.url());
        } catch (RuntimeException e) {
            return Result.EMPTY;
        }
        if (body == null || body.isBlank()) {
            return Result.EMPTY;
        }
        if (svc.geoFrom() != null) {
            Matcher m = svc.geoFrom().matcher(body);
            if (m.find()) {
                String p = normalizeProvince(m.group(1));
                if (ScreenConfigStore.isValidDeployLocation(p)) {
                    return new Result(p, "");
                }
            }
        }
        return new Result("", extractIp(body));
    }

    /** 经地理库解析 IP 得到省级行政区；不在预设列表时返回空串。 */
    private String resolveProvince(String ip) {
        if (ip == null || ip.isEmpty() || geo == null) {
            return "";
        }
        String province = geo.search(ip).province();
        return ScreenConfigStore.isValidDeployLocation(province) ? province : "";
    }

    /** 把「上海市」「广东省」等完整写法归一为「上海」「广东」。 */
    static String normalizeProvince(String value) {
        String s = value == null ? "" : value.trim();
        String canonical = PROVINCE_CANONICAL.get(s);
        if (canonical != null) {
            return canonical;
        }
        return s.replace("自治区", "").replace("省", "").replace("市", "");
    }

    /** 从响应文本中尽力提取首个 IPv4 地址。 */
    static String extractIp(String text) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) {
            return "";
        }
        for (String field : s.split("\\s+")) {
            String f = field.replaceAll("^[：:\\s]+|[：:\\s]+$", "");
            if (IPV4_PATTERN.matcher(f).matches()) {
                return f;
            }
        }
        Matcher m = IPV4_PATTERN.matcher(s);
        return m.find() ? m.group() : "";
    }

    /** 请求识别服务并返回响应文本（截断 1KB）。 */
    private static String fetchText(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(3))
                    .header("User-Agent", "yingzhao-monitor/1.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() / 100 != 2 || resp.body() == null) {
                return "";
            }
            int len = Math.min(resp.body().length, 1024);
            return new String(resp.body(), 0, len, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 返回本机网卡上直接绑定的公网 IPv4（非回环、非私网）。 */
    private static List<String> localPublicIps() {
        List<String> ips = new ArrayList<>();
        try {
            for (NetworkInterface ni : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni == null || !ni.isUp()) {
                    continue;
                }
                for (InetAddress addr : java.util.Collections.list(ni.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) {
                        continue;
                    }
                    if (addr.isLoopbackAddress() || addr.isSiteLocalAddress()
                            || addr.isLinkLocalAddress() || addr.isMulticastAddress()
                            || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    ips.add(addr.getHostAddress());
                }
            }
        } catch (Exception ignored) {
            // 网卡枚举失败时返回空列表，由上层回退默认值
        }
        return ips;
    }

    /** 单个服务的探测结果。 */
    private static final class Result {
        /** 地理直出省份。 */
        final String province;
        /** 提取到的出口 IP。 */
        final String ip;
        /** 空结果。 */
        static final Result EMPTY = new Result("", "");

        /** 构造探测结果。 */
        Result(String province, String ip) {
            this.province = province;
            this.ip = ip;
        }
    }
}
