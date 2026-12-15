package com.inspur.beichen.report;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.inspect.ScopeSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * 报告的周期化调度（与英招 Go 版 schedule.go 对齐）。
 *
 * <p>保存配置即热生效；运行状态（上次运行时间/报告 ID/错误）与配置保存在同一份文档里，
 * 跨重启保留，避免频繁重启时重复生成整周期报告。手动与定时共用同一执行入口。</p>
 */
public class ReportScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(ReportScheduler.class);

    public static final String NAMESPACE = "report_schedule";
    public static final String SCHEDULE_ACTOR = "schedule";
    public static final int DEFAULT_INTERVAL_HOURS = 24;
    public static final int MAX_INTERVAL_HOURS = 720;

    private final ConfigDocumentPersister persister;
    private Function<String, Optional<ScopeResolution>> resolve;
    private final LongSupplier now;
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();

    private final Object lock = new Object();
    private ReportScheduleConfig cfg = new ReportScheduleConfig();
    private Function<GenerateOptions, String> generate;
    private Predicate<String> moduleGate;
    private boolean skipLogged;

    public ReportScheduler(ReportGenerator generator, ConfigDocumentStore documents,
                           Function<String, Optional<ScopeResolution>> resolve, LongSupplier now) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        this.resolve = resolve;
        this.now = now == null ? System::currentTimeMillis : now;
        this.generate = opts -> {
            if (generator == null) {
                throw new IllegalStateException("报告生成器未启用");
            }
            return generator.generateWith(opts);
        };
        load();
    }

    private void load() {
        ReportScheduleConfig initial = new ReportScheduleConfig();
        initial.normalize();
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取报告调度配置失败，使用默认值", e);
            cfg = initial;
            return;
        }
        if (data == null) {
            cfg = initial;
            write(cfg);
            return;
        }
        try {
            ReportScheduleConfig loaded = yaml.readValue(data, ReportScheduleConfig.class);
            if (loaded == null) {
                loaded = initial;
            }
            loaded.normalize();
            cfg = loaded;
        } catch (Exception e) {
            LOG.warn("解析报告调度配置失败，使用默认值", e);
            cfg = initial;
        }
    }

    public void setGenerate(Function<GenerateOptions, String> generate) {
        this.generate = generate;
    }

    public void setModuleGate(Predicate<String> gate) {
        synchronized (lock) {
            this.moduleGate = gate;
        }
    }

    public void setScopeResolver(Function<String, Optional<ScopeResolution>> resolver) {
        synchronized (lock) {
            this.resolve = resolver;
        }
    }

    public ReportScheduleConfig config() {
        synchronized (lock) {
            return cfg;
        }
    }

    public ReportScheduleStatus status() {
        synchronized (lock) {
            ReportScheduleStatus st = new ReportScheduleStatus();
            st.config = cfg;
            if (cfg.lastRunAt > 0) {
                st.last = new ReportScheduleRun(cfg.lastRunAt, cfg.lastReportId, cfg.lastError, false);
                if (cfg.enabled) {
                    st.nextAt = cfg.lastRunAt + (long) cfg.intervalHours * 3_600_000L;
                }
            }
            return st;
        }
    }

    /** 保存配置（热生效）；运行状态字段由调度器维护，这里保留原值。 */
    public void save(ReportScheduleConfig incoming) {
        synchronized (lock) {
            ReportScheduleConfig next = incoming == null ? new ReportScheduleConfig() : incoming;
            next.lastRunAt = cfg.lastRunAt;
            next.lastReportId = cfg.lastReportId;
            next.lastError = cfg.lastError;
            next.normalize();
            write(next);
            cfg = next;
        }
    }

    public ReportScheduleRun runNow(String by, boolean manual) {
        return runNow(by, manual, null);
    }

    /**
     * 立即生成一次报告。{@code current} 非 null 时直接使用调用方折算好的当前身份范围
     * （请求路径用，避免再依赖调度器的身份解析器）；否则按配置保存者/点击者重新解析。
     */
    public ReportScheduleRun runNow(String by, boolean manual, ScopeResolution current) {
        ReportScheduleConfig snapshot;
        synchronized (lock) {
            snapshot = cfg;
        }
        ReportScheduleRun run = new ReportScheduleRun(now.getAsLong(), "", "", manual);
        String actor = by == null ? "" : by.trim();
        if (actor.isEmpty()) {
            actor = SCHEDULE_ACTOR;
        }
        ScopeSnapshot scope;
        Map<String, String> skipped;
        try {
            ScopeResolution eff = effectiveScope(snapshot, by, manual, current);
            scope = eff.scope();
            skipped = eff.skipped();
        } catch (RuntimeException e) {
            run.error = e.getMessage() == null ? e.toString() : e.getMessage();
            LOG.warn("周期化报告本轮未生成: reason={}, actor={}", run.error, actor);
            recordRun(run);
            return run;
        }
        try {
            GenerateOptions opts = new GenerateOptions(snapshot.type, snapshot.sections,
                    scope, skipped, actor);
            String id = generate.apply(opts);
            run.reportId = id == null ? "" : id;
        } catch (RuntimeException e) {
            run.error = e.getMessage() == null ? e.toString() : e.getMessage();
            LOG.error("周期化报告生成失败: type={}", snapshot.type, e);
        }
        recordRun(run);
        return run;
    }

    private ScopeResolution effectiveScope(ReportScheduleConfig cfg, String by, boolean manual,
                                           ScopeResolution current) {
        ScopeSnapshot saved = cfg.scope != null ? cfg.scope : ScopeSnapshot.all();
        if (current != null) {
            ScopeSnapshot eff = saved.intersect(current.scope() == null
                    ? ScopeSnapshot.all() : current.scope());
            if (eff.isEmpty()) {
                throw new IllegalStateException("范围收窄为空（受限且没有任何节点），未生成");
            }
            return new ScopeResolution(eff, current.skipped() == null ? Map.of() : current.skipped());
        }
        if (resolve == null) {
            if (saved.isEmpty()) {
                throw new IllegalStateException("范围为空（受限且没有任何节点），未生成");
            }
            return new ScopeResolution(saved, null);
        }
        String who = manual ? (by == null ? "" : by.trim()) : (cfg.savedBy == null ? "" : cfg.savedBy);
        Optional<ScopeResolution> curOpt = resolve.apply(who);
        if (curOpt == null || curOpt.isEmpty()) {
            throw new IllegalStateException("身份 \"" + who + "\" 已不存在或已停用，未生成（fail-closed）");
        }
        ScopeResolution cur = curOpt.get();
        ScopeSnapshot eff = saved.intersect(cur.scope() == null ? ScopeSnapshot.all() : cur.scope());
        if (eff.isEmpty()) {
            throw new IllegalStateException("范围收窄为空（受限且没有任何节点），未生成");
        }
        return new ScopeResolution(eff, cur.skipped());
    }

    private void recordRun(ReportScheduleRun run) {
        synchronized (lock) {
            cfg.lastRunAt = run.at;
            cfg.lastReportId = run.reportId == null ? "" : run.reportId;
            cfg.lastError = run.error == null ? "" : run.error;
            try {
                write(cfg);
            } catch (RuntimeException e) {
                LOG.warn("报告调度状态落盘失败（下次重启可能重复生成一次）", e);
            }
        }
    }

    /** 每分钟检查是否到点；启动时不立即生成（是否到点由跨重启保留的 lastRunAt 判断）。 */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void tick() {
        if (moduleDisabled()) {
            return;
        }
        ReportScheduleConfig snapshot;
        synchronized (lock) {
            snapshot = cfg;
        }
        if (!snapshot.enabled) {
            return;
        }
        long intervalMs = (long) snapshot.intervalHours * 3_600_000L;
        if (snapshot.lastRunAt > 0 && now.getAsLong() - snapshot.lastRunAt < intervalMs) {
            return;
        }
        runNow("", false);
    }

    private boolean moduleDisabled() {
        synchronized (lock) {
            boolean disabled = moduleGate != null && (moduleGate.test("report") || moduleGate.test("alerting"));
            if (disabled) {
                if (!skipLogged) {
                    LOG.info("模块已关闭，跳过执行: module=report");
                    skipLogged = true;
                }
            } else {
                skipLogged = false;
            }
            return disabled;
        }
    }

    private void write(ReportScheduleConfig config) {
        try {
            byte[] data = yaml.writeValueAsBytes(config);
            persister.save(data, "");
        } catch (Exception e) {
            throw new IllegalStateException("保存报告调度配置失败", e);
        }
    }
}
