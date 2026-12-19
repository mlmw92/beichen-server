package com.inspur.beichen.nginxaccess;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.lionsoul.ip2region.xdb.Searcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;

/**
 * IP 地理库数据源：优先加载磁盘上的覆盖文件（可经 Web 端上传更新，无需重新打包 server），
 * 覆盖文件不存在或损坏时回退到随程序内置的 ip2region v4 库；替换后立即对所有查询生效。
 */
public class GeoDb {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(GeoDb.class);
    /** 内置地理库类路径资源。 */
    public static final String BUILTIN_RESOURCE = "/geoip/ip2region_v4.xdb";
    /** 用于校验一份 xdb 是否可正常查询的样本 IP。 */
    private static final List<String> PROBE_IPS = List.of("114.114.114.114", "8.8.8.8");
    /** 内置库字节缓存（全进程共享，避免重复读取 11MB 资源）。 */
    private static volatile byte[] builtinData;
    /** RFC3339 秒级时间格式器。 */
    private static final DateTimeFormatter RFC3339 = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** 覆盖文件路径；为空表示不启用覆盖，仅使用内置库。 */
    private final String overridePath;
    /** 当前生效的查询器。 */
    private volatile Searcher searcher;
    /** 当前生效库信息。 */
    private volatile DBInfo info;

    /**
     * 当前生效的 IP 地理库信息。
     *
     * @param source    builtin=随程序内置；custom=运行时覆盖文件
     * @param path      覆盖文件路径（未配置时为空）
     * @param size      当前生效库的字节数
     * @param sha256    当前生效库的完整校验和
     * @param updatedAt 覆盖文件的修改时间（RFC3339），内置库为空
     * @param loaded    是否已成功加载
     * @param error     加载失败原因（无错误时省略）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DBInfo(String source, String path, long size, String sha256,
                         String updatedAt, boolean loaded, String error) {
    }

    /**
     * 创建地理库：先加载内置库，再按配置的覆盖路径尝试加载覆盖文件；
     * 覆盖文件不存在时静默回退内置库，损坏时记录告警并回退内置库。
     */
    public GeoDb(String overridePath) {
        this.overridePath = overridePath == null ? "" : overridePath.trim();
        Searcher builtin;
        DBInfo builtinInfo;
        try {
            builtin = newSearcher(loadBuiltinBytes());
            builtinInfo = new DBInfo("builtin", this.overridePath, (long) builtinData.length,
                    sha256(builtinData), "", true, "");
        } catch (Exception e) {
            builtin = null;
            builtinInfo = new DBInfo("builtin", this.overridePath, 0, "", "", false, message(e));
        }
        this.searcher = builtin;
        this.info = builtinInfo;
        if (!this.overridePath.isEmpty()) {
            loadOverride();
        }
    }

    /** 读取类路径内置库字节并缓存。 */
    private static synchronized byte[] loadBuiltinBytes() throws IOException {
        if (builtinData != null) {
            return builtinData;
        }
        try (InputStream in = GeoDb.class.getResourceAsStream(BUILTIN_RESOURCE)) {
            if (in == null) {
                throw new IOException("缺少内置 IP 地理库资源: " + BUILTIN_RESOURCE);
            }
            builtinData = in.readAllBytes();
            return builtinData;
        }
    }

    /** 启动时加载覆盖文件；不存在时保持内置库，损坏时告警并保持内置库。 */
    private synchronized void loadOverride() {
        Path path = Path.of(overridePath);
        byte[] data;
        try {
            data = Files.readAllBytes(path);
        } catch (NoSuchFileException e) {
            return;
        } catch (IOException e) {
            LOG.warn("读取 IP 地理库覆盖文件失败，已回退内置库: path={}, err={}", overridePath, message(e));
            return;
        }
        try {
            Searcher custom = newSearcher(data);
            searcher = custom;
            info = new DBInfo("custom", overridePath, data.length, sha256(data),
                    formatTime(Files.getLastModifiedTime(path).toMillis()), true, "");
        } catch (Exception e) {
            LOG.warn("加载 IP 地理库覆盖文件失败，已回退内置库: path={}, err={}", overridePath, message(e));
        }
    }

    /** 返回当前配置的覆盖文件路径（未配置时为空串）。 */
    public String overridePath() {
        return overridePath;
    }

    /** 返回当前生效库信息快照。 */
    public DBInfo info() {
        return info;
    }

    /**
     * 用上传的 xdb 内容替换覆盖文件并立即热加载；校验不通过时保持原库不变。
     * 所有失败以 {@link IllegalArgumentException} 抛出，消息与 Go 版一致，供接口返回 400。
     */
    public synchronized DBInfo replace(byte[] data) {
        if (overridePath.isEmpty()) {
            throw new IllegalArgumentException("未配置 IP 地理库存放路径（application.yml: beichen.geoip-file）");
        }
        if (data == null) {
            throw new IllegalArgumentException("文件过小，不是有效的 ip2region xdb 文件");
        }
        Searcher next = newSearcher(data);
        Path path = Path.of(overridePath);
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalArgumentException("创建目录失败: " + message(e));
            }
        }
        Path tmp = Path.of(overridePath + ".tmp");
        try {
            Files.write(tmp, data);
        } catch (IOException e) {
            throw new IllegalArgumentException("写入文件失败: " + message(e));
        }
        try {
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响错误返回
            }
            throw new IllegalArgumentException("替换文件失败: " + message(e));
        }
        DBInfo nextInfo = new DBInfo("custom", overridePath, data.length, sha256(data),
                formatTime(System.currentTimeMillis()), true, "");
        searcher = next;
        info = nextInfo;
        return nextInfo;
    }

    /** 删除覆盖文件并回退到随程序内置的地理库。 */
    public synchronized DBInfo reset() {
        if (!overridePath.isEmpty()) {
            try {
                Files.deleteIfExists(Path.of(overridePath));
            } catch (IOException e) {
                throw new IllegalStateException("删除覆盖文件失败: " + message(e));
            }
        }
        try {
            byte[] data = loadBuiltinBytes();
            Searcher builtin = newSearcher(data);
            DBInfo next = new DBInfo("builtin", overridePath, data.length, sha256(data), "", true, "");
            searcher = builtin;
            info = next;
            return next;
        } catch (Exception e) {
            throw new IllegalStateException("加载内置 IP 地理库失败: " + message(e));
        }
    }

    /**
     * 用当前库查询原始 region 串（国家|省份|城市|ISP|国家代码）。
     * 库未加载或 IP 非法时抛出异常，供测试查询接口返回 400。
     */
    public String searchRaw(String ip) throws Exception {
        Searcher s = searcher;
        if (s == null) {
            throw new IllegalStateException("IP 地理库未加载");
        }
        return s.search(ip);
    }

    /** 查询 IP 归属地；查询失败返回空字段。 */
    public Geo.Location search(String ip) {
        try {
            return Geo.parseRegion(searchRaw(ip));
        } catch (Exception e) {
            return Geo.Location.EMPTY;
        }
    }

    /** 返回「国家 省份 城市」紧凑展示串；查询失败返回空串。 */
    public String compactLocation(String ip) {
        return new Geo(this).compactLocation(ip);
    }

    /**
     * 校验并构造查询器：既要能解析 xdb 头，也要能实际查出结果，
     * 避免上传了截断或格式错误的文件后 IP 归属全部变空。
     */
    private static Searcher newSearcher(byte[] data) {
        if (data == null || data.length < 1024) {
            throw new IllegalArgumentException("文件过小，不是有效的 ip2region xdb 文件");
        }
        validateHeader(data);
        Searcher s;
        try {
            s = Searcher.newWithBuffer(data);
        } catch (Exception e) {
            throw new IllegalArgumentException("不是有效的 ip2region v4 xdb 文件: " + message(e));
        }
        boolean ok = false;
        for (String ip : PROBE_IPS) {
            try {
                String region = s.search(ip);
                if (region != null && !region.isEmpty()) {
                    ok = true;
                    break;
                }
            } catch (Exception ignored) {
                // 单个样本失败时继续尝试其他样本
            }
        }
        if (!ok) {
            throw new IllegalArgumentException("库校验失败：样本 IP 查询无结果，请确认为 ip2region v4（IPv4）格式");
        }
        return s;
    }

    /**
     * 校验 ip2region xdb 头部关键字段：IP 版本必须为 4（IPv4），
     * 且起始/结束索引指针必须落在文件范围内；Java Searcher 本身不做这些校验。
     */
    private static void validateHeader(byte[] data) {
        int ipVersion = readU16LE(data, 16);
        int startIndexPtr = readI32LE(data, 8);
        int endIndexPtr = readI32LE(data, 12);
        if (ipVersion != 4) {
            throw new IllegalArgumentException("不是有效的 ip2region v4 xdb 文件: IP 版本字段无效(" + ipVersion + ")");
        }
        if (startIndexPtr <= 256 || endIndexPtr <= startIndexPtr || endIndexPtr >= data.length) {
            throw new IllegalArgumentException("不是有效的 ip2region v4 xdb 文件: 索引指针越界");
        }
    }

    /** 读取小端无符号 16 位整数。 */
    private static int readU16LE(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    /** 读取小端 32 位有符号整数。 */
    private static int readI32LE(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }

    /** 计算字节数组的 SHA-256 十六进制摘要。 */
    private static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 毫秒时间戳格式化为 RFC3339 秒级字符串。 */
    private static String formatTime(long epochMs) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.SECONDS)
                .format(RFC3339);
    }

    /** 取异常消息；没有 message 时退回异常类型文本。 */
    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
