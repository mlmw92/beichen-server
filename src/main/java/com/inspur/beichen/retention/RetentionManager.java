package com.inspur.beichen.retention;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.report.ReportGenerator;
import com.inspur.beichen.security.SecurityStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 数据保留策略管理器：持久化策略到配置文档 {@code retention}（明文 YAML），
 * 汇总各类数据现状，并按策略清理告警处置记录、巡检报告与审计事件。
 *
 * <p>与 Go 版 {@code internal/server/retention} 对齐：待处理告警记录一律保留；
 * 巡检报告文件与历史索引必须一起裁剪；时序库保留期只读探测 {@code /flags} 展示；
 * 集中日志由外部后端（VictoriaLogs）接管时显式说明，不假装纳管。</p>
 */
public class RetentionManager {

    /** 配置文档命名空间（与 Go 版一致）。 */
    public static final String NAMESPACE = "retention";
    /** 时序库探测超时。 */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    /** 时序库 /flags 响应读取上限（1MB）。 */
    private static final int PROBE_MAX_BYTES = 1 << 20;

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(RetentionManager.class);

    /** 配置文档持久化器（明文 YAML）。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml;
    /** 告警处置存储。 */
    private final AckStore acks;
    /** 巡检报告生成器。 */
    private final ReportGenerator reports;
    /** 审计事件存储。 */
    private final AuditStore audit;
    /** 安全中心存储。 */
    private final SecurityStore security;
    /** 时序库地址（用于只读探测保留参数）。 */
    private final String tsdbAddr;
    /** 外部日志后端标识（非空表示日志由外部后端接管）。 */
    private final String logsExternal;
    /** 时钟源。 */
    private final LongSupplier clock;

    /** 当前策略保护锁。 */
    private final Object lock = new Object();
    /** 当前内存中的策略。 */
    private RetentionConfig config;
    /** 最近一次清理结果。 */
    private volatile CleanupResult lastCleanup;

    /** 使用系统时钟创建管理器并加载配置文档（不存在时落盘默认策略）。 */
    public RetentionManager(ConfigDocumentStore documents, AckStore acks, ReportGenerator reports,
                            AuditStore audit, SecurityStore security, String tsdbAddr,
                            String logsExternal) {
        this(documents, acks, reports, audit, security, tsdbAddr, logsExternal, System::currentTimeMillis);
    }

    /** 指定时钟源创建管理器（测试用）。 */
    public RetentionManager(ConfigDocumentStore documents, AckStore acks, ReportGenerator reports,
                            AuditStore audit, SecurityStore security, String tsdbAddr,
                            String logsExternal, LongSupplier clock) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        this.yaml = YAMLMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .build();
        this.acks = acks;
        this.reports = reports;
        this.audit = audit;
        this.security = security;
        this.tsdbAddr = tsdbAddr == null ? "" : tsdbAddr;
        this.logsExternal = logsExternal == null ? "" : logsExternal;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.config = loadOrInit();
    }

    /** 加载已有配置文档；不存在时保存默认策略，解析失败时抛出异常避免静默丢配置。 */
    private RetentionConfig loadOrInit() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            throw new IllegalStateException("读取数据保留配置失败: " + e.getMessage(), e);
        }
        if (data == null) {
            RetentionConfig initial = RetentionConfig.defaults();
            try {
                persister.save(yaml.writeValueAsBytes(initial), "retention");
            } catch (Exception e) {
                throw new IllegalStateException("初始化数据保留配置失败: " + e.getMessage(), e);
            }
            return initial;
        }
        RetentionConfig cfg = RetentionConfig.defaults();
        if (data.length > 0 && !new String(data, StandardCharsets.UTF_8).isBlank()) {
            try {
                cfg = yaml.readerForUpdating(cfg).readValue(data);
            } catch (Exception e) {
                throw new IllegalStateException("解析数据保留配置失败: " + e.getMessage(), e);
            }
        }
        cfg.normalize();
        return cfg;
    }

    /** 返回当前策略副本。 */
    public RetentionConfig getConfig() {
        synchronized (lock) {
            return config.copy();
        }
    }

    /** 归一化、持久化并热生效保留策略；保存失败抛出异常。 */
    public void save(RetentionConfig cfg) {
        if (cfg == null) {
            throw new IllegalArgumentException("保留策略不能为空");
        }
        RetentionConfig next = cfg.copy();
        next.normalize();
        byte[] data;
        try {
            data = yaml.writeValueAsBytes(next);
        } catch (Exception e) {
            throw new IllegalStateException("序列化保留策略失败: " + e.getMessage(), e);
        }
        persister.save(data, "retention");
        synchronized (lock) {
            config = next;
        }
    }

    /** 返回最近一次清理结果（未清理过为 null）。 */
    public CleanupResult lastCleanup() {
        return lastCleanup;
    }

    /** 按当前策略立即清理一次（不受 enabled 开关限制）。 */
    public CleanupResult cleanupNow() {
        return cleanup(getConfig());
    }

    /** 执行一次清理并记录最近结果。 */
    private CleanupResult cleanup(RetentionConfig cfg) {
        long nowMs = clock.getAsLong();
        CleanupResult res = new CleanupResult();
        res.at = nowMs;

        boolean actionable = (cfg.acksDays > 0 && acks != null)
                || (cfg.reportsDays > 0 && reports != null)
                || (cfg.auditDays > 0 && audit != null);
        boolean anySource = acks != null || reports != null || audit != null;
        if (!anySource && logsExternal.isEmpty()) {
            res.skipped = "未接入可清理的数据源";
        } else if (!actionable && !logsExternal.isEmpty()) {
            res.skipped = "集中日志由外部后端（" + logsExternal + "）负责保留与容量，平台不执行日志清理";
        } else if (!actionable) {
            res.skipped = "保留天数均为 0 或对应数据源未接入（无可清理内容）";
        }

        if (cfg.acksDays > 0 && acks != null) {
            long cutoff = minusDays(nowMs, cfg.acksDays);
            res.acksCutoff = cutoff;
            try {
                res.acksRemoved = acks.pruneHandled(cutoff);
            } catch (RuntimeException e) {
                addError(res, "告警处置清理失败: " + e.getMessage());
                LOG.warn("告警处置清理失败", e);
            }
        }

        if (cfg.auditDays > 0 && audit != null) {
            long cutoff = minusDays(nowMs, cfg.auditDays);
            res.auditCutoff = cutoff;
            try {
                res.auditRemoved = audit.prune(cutoff);
            } catch (RuntimeException e) {
                addError(res, "审计事件清理失败: " + e.getMessage());
                LOG.warn("审计事件清理失败", e);
            }
            try {
                res.auditRowsRemoved = audit.pruneRows(AuditStore.MAX_ROWS);
            } catch (RuntimeException e) {
                addError(res, "审计条数裁剪失败: " + e.getMessage());
                LOG.warn("审计条数裁剪失败", e);
            }
        }

        if (cfg.reportsDays > 0 && reports != null) {
            long cutoff = minusDays(nowMs, cfg.reportsDays);
            res.reportsCutoff = cutoff;
            ReportGenerator.PruneResult pruned = reports.pruneBefore(cutoff);
            res.reportFilesRemoved = pruned.files();
            res.reportHistoryRemoved = pruned.history();
            res.freedBytes += pruned.bytes();
        }

        lastCleanup = res;
        return res;
    }

    /** 追加一项清理失败原因（错误列表按需创建，未出错时保持 null 以便 JSON 省略）。 */
    private static void addError(CleanupResult res, String message) {
        if (res.errors == null) {
            res.errors = new ArrayList<>();
        }
        res.errors.add(message);
    }

    /** 按自然日回退天数得到截止时间戳（毫秒）。 */
    private static long minusDays(long nowMs, int days) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
                .minusDays(days).toInstant().toEpochMilli();
    }

    /** 汇总当前保留现状（含时序库只读探测）。 */
    public Status status() {
        Status out = new Status();
        out.config = getConfig();
        out.logsBackend = logsExternal.isEmpty() ? null : logsExternal;
        if (acks != null) {
            AckStore.AckStats s = acks.stats();
            out.acks.total = s.total();
            out.acks.handled = s.handled();
            out.acks.oldest = s.oldest();
        }
        if (reports != null) {
            ReportGenerator.Stats s = reports.stats();
            out.reports.files = s.files();
            out.reports.bytes = s.bytes();
        }
        if (audit != null) {
            out.audit.count = (int) audit.count(null, null);
            out.audit.cap = AuditStore.MAX_ROWS;
        }
        if (security != null) {
            out.security.count = security.count();
            out.security.cap = SecurityStore.MAX_EVENTS;
        }
        out.tsdb.addr = tsdbAddr;
        try {
            out.tsdb.setting = probeTsdbRetention(tsdbAddr);
        } catch (RuntimeException e) {
            out.tsdb.error = e.getMessage();
        }
        out.lastCleanup = lastCleanup;
        return out;
    }

    /**
     * 只读探测时序库保留参数：请求 VictoriaMetrics 系列暴露的 {@code /flags} 纯文本，
     * 查找显式设置的 retentionPeriod 或 retentionFilter。
     *
     * @param addr 时序库地址
     * @return 形如 {@code -retentionPeriod=3} 的参数描述
     * @throws IllegalStateException 未配置、无法连接、非 200 或未显式暴露保留参数
     */
    public static String probeTsdbRetention(String addr) {
        String base = addr == null ? "" : addr.trim();
        if (base.isEmpty()) {
            throw new IllegalStateException("未配置时序库地址");
        }
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(PROBE_TIMEOUT)
                .build();
        String url = base.replaceAll("/+$", "") + "/flags";
        String body;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(PROBE_TIMEOUT).GET().build();
            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int status = resp.statusCode();
            if (status != 200) {
                try (InputStream in = resp.body()) {
                    in.readAllBytes();
                } catch (Exception ignored) {
                }
                throw new IllegalStateException("时序库返回 HTTP " + status);
            }
            try (InputStream in = resp.body()) {
                byte[] bytes = in.readNBytes(PROBE_MAX_BYTES);
                body = new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("无法连接时序库: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalStateException("无法连接时序库: " + describe(e), e);
        }
        for (String line : body.split("\n")) {
            String[] parsed = parseTsdbFlagLine(line);
            if (parsed == null) {
                continue;
            }
            if (parsed[0].endsWith("retentionPeriod") || parsed[0].endsWith("retentionFilter")) {
                return parsed[0] + "=" + parsed[1];
            }
        }
        throw new IllegalStateException("时序库未显式暴露保留参数，当前保留期由其后端默认值决定");
    }

    /** 提取异常描述：优先 message，为空时用异常类名。 */
    private static String describe(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    /**
     * 解析 /flags 响应的一行 {@code -key="value"}（值可带或不带引号）。
     *
     * @return {@code [key, value]}；空行或不认识的形态返回 null
     */
    static String[] parseTsdbFlagLine(String line) {
        if (line == null) {
            return null;
        }
        String s = line.trim();
        if (!s.startsWith("-")) {
            return null;
        }
        s = s.substring(1);
        int i = s.indexOf('=');
        if (i <= 0) {
            return null;
        }
        String key = s.substring(0, i).trim();
        String value = s.substring(i + 1).trim();
        while (value.startsWith("\"")) {
            value = value.substring(1);
        }
        while (value.endsWith("\"")) {
            value = value.substring(0, value.length() - 1);
        }
        if (key.isEmpty()) {
            return null;
        }
        return new String[]{"-" + key, value};
    }

    /** 内置上限约束的数据类现状。 */
    public static class BuiltinLimit {
        /** 当前条数。 */
        public int count;
        /** 内置上限。 */
        public int cap;
    }

    /** 告警处置记录统计。 */
    public static class AckStatus {
        /** 总记录数。 */
        public int total;
        /** 已处置记录数。 */
        public int handled;
        /** 最早一条记录的最后操作时间（毫秒）；无记录为 0。 */
        public long oldest;
    }

    /** 巡检报告占用统计。 */
    public static class ReportStatus {
        /** HTML 文件数。 */
        public int files;
        /** 文件总字节数。 */
        public long bytes;
    }

    /** 集中日志占用统计（外部后端接管时恒为零）。 */
    public static class LogStatus {
        /** 日志来源数。 */
        public int sources;
        /** 日期分片数。 */
        public int days;
        /** 文件数。 */
        public int files;
        /** 总字节数。 */
        public long bytes;
    }

    /** 时序库保留参数探测结果（只读）。 */
    public static class TsdbStatus {
        /** 时序库地址。 */
        public String addr = "";
        /** 探测到的保留参数描述。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String setting;
        /** 探测失败原因。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String error;
    }

    /** 一次清理的结果。 */
    public static class CleanupResult {
        /** 清理时间（毫秒时间戳）。 */
        public long at;
        /** 删除的告警处置记录数。 */
        public int acksRemoved;
        /** 告警处置截止时间戳。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public long acksCutoff;
        /** 按时间删除的审计事件数。 */
        public int auditRemoved;
        /** 审计时间截止时间戳。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public long auditCutoff;
        /** 按条数兜底裁剪掉的审计事件数。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public int auditRowsRemoved;
        /** 删除的报告文件数。 */
        public int reportFilesRemoved;
        /** 删除的报告历史条目数。 */
        public int reportHistoryRemoved;
        /** 报告截止时间戳。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public long reportsCutoff;
        /** 集中日志删除的日期分片数。 */
        public int logDirsRemoved;
        /** 集中日志删除的文件数。 */
        public int logFilesRemoved;
        /** 日志截止时间戳。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public long logsCutoff;
        /** 释放的磁盘字节数。 */
        public long freedBytes;
        /** 未执行清理的原因。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String skipped;
        /** 本次清理中失败的分项。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public List<String> errors;
    }

    /** 数据保留现状。 */
    public static class Status {
        /** 当前策略。 */
        public RetentionConfig config;
        /** 告警处置记录统计。 */
        public AckStatus acks = new AckStatus();
        /** 巡检报告占用。 */
        public ReportStatus reports = new ReportStatus();
        /** 集中日志占用。 */
        public LogStatus logs = new LogStatus();
        /** 审计事件条数与上限。 */
        public BuiltinLimit audit = new BuiltinLimit();
        /** 安全事件条数与上限。 */
        public BuiltinLimit security = new BuiltinLimit();
        /** 时序库保留探测。 */
        public TsdbStatus tsdb = new TsdbStatus();
        /** 最近一次清理结果。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public CleanupResult lastCleanup;
        /** 集中日志后端标识。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String logsBackend;
    }
}
