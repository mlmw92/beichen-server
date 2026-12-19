package com.inspur.beichen.nginxaccess;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * IP 地理库管理接口：状态查询、上传 xdb 替换、恢复内置库与测试查询。
 * 权限点统一为 {@code system:config}；该入口独立于系统升级，不重启 server。
 */
@RestController
public class GeoipController {

    /** IP 地理库文件最大 64 MB（ip2region v4 全量库约 11 MB）。 */
    public static final long MAX_BYTES = 64L << 20;
    /** 用于展示库是否正常工作的固定样本 IP。 */
    private static final List<String> SAMPLE_IPS = List.of("114.114.114.114", "223.5.5.5", "8.8.8.8");

    /** 地理库数据源。 */
    private final GeoDb db;
    /** 归属地查询器。 */
    private final Geo geo;

    /** 注入地理库数据源并创建查询器。 */
    public GeoipController(GeoDb db) {
        this.db = db;
        this.geo = new Geo(db);
    }

    /** 单条样本/测试查询结果。 */
    public static class GeoipSample {
        /** 查询 IP。 */
        public String ip;
        /** 国家中文名。 */
        public String country;
        /** 省份简称。 */
        public String province;
        /** 城市。 */
        public String city;
        /** 原始分段串。 */
        public String region;
    }

    /** 返回当前生效的 IP 地理库信息与样本查询结果。 */
    @GetMapping("/api/v1/system/geoip")
    @RequirePermission("system:config")
    public Map<String, Object> status() {
        return buildResp();
    }

    /**
     * 上传 ip2region v4 xdb 文件替换 IP 地理库并立即热加载。
     * 表单字段 {@code file}；未配置存放路径返回 503，文件缺失/格式或校验错误返回 400。
     */
    @PostMapping("/api/v1/system/geoip/upload")
    @RequirePermission("system:config")
    public ResponseEntity<?> upload(@RequestParam(value = "file", required = false) MultipartFile file) {
        if (db.overridePath().isEmpty()) {
            return ResponseEntity.status(503).body(Map.of("error",
                    "未配置 IP 地理库存放路径（application.yml: beichen.geoip-file）"));
        }
        if (file == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少上传文件（表单字段 file）"));
        }
        String filename = file.getOriginalFilename();
        if (filename != null && !filename.isEmpty()
                && !filename.toLowerCase(Locale.ROOT).endsWith(".xdb")) {
            return ResponseEntity.badRequest().body(Map.of("error", "仅支持 ip2region v4 的 .xdb 文件"));
        }
        if (file.getSize() > MAX_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("error", "解析上传内容失败：文件超过 64 MB"));
        }
        byte[] data;
        try {
            data = file.getBytes();
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "读取上传文件失败：" + message(e)));
        }
        if (data.length > MAX_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("error", "解析上传内容失败：文件超过 64 MB"));
        }
        try {
            db.replace(data);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", message(e)));
        }
        return ResponseEntity.ok(buildResp());
    }

    /** 删除覆盖文件，回退到随程序内置的地理库。 */
    @PostMapping("/api/v1/system/geoip/reset")
    @RequirePermission("system:config")
    public ResponseEntity<?> reset() {
        try {
            db.reset();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(500).body(Map.of("error", message(e)));
        }
        return ResponseEntity.ok(buildResp());
    }

    /** 用当前库查询指定 IP，便于更新后验证归属地。 */
    @GetMapping("/api/v1/system/geoip/test")
    @RequirePermission("system:config")
    public ResponseEntity<?> test(@RequestParam(value = "ip", required = false) String ip) {
        String target = ip == null ? "" : ip.trim();
        if (target.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少参数 ip"));
        }
        String region;
        try {
            region = db.searchRaw(target);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "查询失败：" + message(e)));
        }
        return ResponseEntity.ok(sample(target, region));
    }

    /** 组装状态响应：库信息字段平铺，附加是否可写与样本查询结果。 */
    private Map<String, Object> buildResp() {
        GeoDb.DBInfo info = db.info();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", info.source());
        body.put("path", info.path());
        body.put("size", info.size());
        body.put("sha256", info.sha256());
        body.put("updatedAt", info.updatedAt());
        body.put("loaded", info.loaded());
        // 与 Go 版 error 字段 omitempty 口径一致：无错误时不输出
        if (info.error() != null && !info.error().isEmpty()) {
            body.put("error", info.error());
        }
        body.put("editable", !db.overridePath().isEmpty());
        List<GeoipSample> samples = new ArrayList<>();
        for (String ip : SAMPLE_IPS) {
            try {
                String region = db.searchRaw(ip);
                samples.add(sample(ip, region));
            } catch (Exception ignored) {
                // 单个样本查询失败时跳过
            }
        }
        body.put("samples", samples);
        return body;
    }

    /** 把原始 region 串拆成展示字段。 */
    private GeoipSample sample(String ip, String region) {
        GeoipSample row = new GeoipSample();
        row.ip = ip;
        row.region = region;
        Geo.Location loc = geo.search(ip);
        row.country = loc.country();
        row.province = loc.province();
        row.city = loc.city();
        return row;
    }

    /** 超过全局单文件上限时返回 400。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.badRequest().body(Map.of("error",
                "解析上传内容失败：文件超过服务端上传大小上限"));
    }

    /** multipart 请求格式异常时返回 400，并保留底层原因。 */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> badMultipart(MultipartException e) {
        return ResponseEntity.badRequest().body(Map.of("error",
                "解析上传内容失败：" + (e.getMessage() == null ? "请求格式不合法" : e.getMessage())));
    }

    /** 取异常消息；没有 message 时退回异常类型文本。 */
    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
