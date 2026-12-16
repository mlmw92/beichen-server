package com.inspur.beichen.inspect;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * 配置巡检的周期化调度。
 *
 * <p>与手动巡检共用同一个执行入口（{@link #runNow}），因此「上次运行」的口径一致。
 * 实际范围 = 配置保存时的范围快照 ∩ 触发身份的当前范围：交集只朝收窄方向变，
 * 身份解析不到或交集为空时拒绝执行，而不是产出一份「0 资产 0 差异」的记录。</p>
 */
public class InspectScheduler {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(InspectScheduler.class);

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "inspect_schedule";
    /** 定时触发的操作者标识。 */
    public static final String SCHEDULE_ACTOR = "schedule";

    /** 调度检查间隔（毫秒）。 */
    private static final long TICK_MS = 60_000;

    /** 巡检服务。 */
    private final InspectService service;
    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** 按用户名解析当前主体。 */
    private final Function<String, Optional<AuthPrincipal>> resolve;
    /** 时钟。 */
    private final LongSupplier now;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();

    /** 当前配置（热更新）。 */
    private volatile InspectScheduleConfig config = new InspectScheduleConfig();
    /** 并发保护锁。 */
    private final Object lock = new Object();
    /** 是否正在执行巡检（防止重入）。 */
    private boolean running;
    /** 模块关闭判定函数：命中 inspect 或 assets 时跳过自动巡检（手动执行不受影响）。 */
    private volatile Predicate<String> moduleGate;

    /** 构造器，注入巡检服务、配置文档存储、身份解析器与时钟，并加载已保存的调度配置。 */
    public InspectScheduler(InspectService service, ConfigDocumentStore documents,
                            Function<String, Optional<AuthPrincipal>> resolve, LongSupplier now) {
        this.service = service;
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        this.resolve = resolve;
        this.now = now == null ? System::currentTimeMillis : now;
        config.normalize();
        load();
    }

    /** 加载持久化配置（失败时保留默认值）。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取周期化巡检配置失败，使用默认值", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            InspectScheduleConfig cfg = yaml.readValue(data, InspectScheduleConfig.class);
            if (cfg != null) {
                cfg.normalize();
                config = cfg;
            }
        } catch (Exception e) {
            LOG.warn("解析周期化巡检配置失败，使用默认值", e);
        }
    }

    /** 返回当前配置。 */
    public InspectScheduleConfig config() {
        return config;
    }

    /** 按身份折算范围快照：节点维度取可见节点，业务标签维度取生效选择器。 */
    public ScopeSnapshot scopeOf(AuthPrincipal principal) {
        ScopeSnapshot s = new ScopeSnapshot();
        if (principal != null && !principal.isGlobal()) {
            s.nodeMode = ScopeSnapshot.MODE_LIMITED;
            s.nodes = service.allowedNodes(principal);
        } else {
            s.nodeMode = ScopeSnapshot.MODE_ALL;
            s.nodes = null;
        }
        if (principal != null && principal.scope() != null && principal.scope().limitsAssets()) {
            s.assetMode = ScopeSnapshot.MODE_LIMITED;
            List<ScopeLabel> labels = new ArrayList<>();
            for (Scope.AssetScope sel : principal.scope().effectiveAssetSelectors()) {
                labels.add(new ScopeLabel(sel.key, sel.value));
            }
            s.labels = labels;
        } else {
            s.assetMode = ScopeSnapshot.MODE_ALL;
            s.labels = null;
        }
        s.normalize();
        return s;
    }

    /** 保存配置（热生效）；运行状态字段保留原值，范围由调用方按身份折算后传入。 */
    public synchronized void save(InspectScheduleConfig incoming, String actor) {
        InspectScheduleConfig next = incoming == null ? new InspectScheduleConfig() : incoming;
        // 调用方传了空快照就沿用旧的，避免「客户端把范围抹成不限」。
        boolean scopeBlank = (next.scope == null)
                || (isBlank(next.scope.nodeMode) && isBlank(next.scope.assetMode));
        if (scopeBlank) {
            next.scope = config.scope;
        }
        next.lastRunAt = config.lastRunAt;
        next.lastRunId = config.lastRunId;
        next.lastManual = config.lastManual;
        next.lastError = config.lastError;
        next.lastChangedBy = actor == null ? "" : actor;
        next.lastChangedAt = now.getAsLong();
        next.normalize();
        write(next);
        config = next;
    }

    /** 返回调度现状（配置、上次运行摘要、下次预计执行时间）。 */
    public InspectScheduleStatus status() {
        InspectScheduleConfig cfg = config;
        InspectScheduleRun last = null;
        long nextAt = 0;
        if (cfg.lastRunAt > 0) {
            last = new InspectScheduleRun(cfg.lastRunAt, cfg.lastRunId, cfg.lastError,
                    cfg.lastManual, null, 0, 0, false);
            if (cfg.enabled) {
                nextAt = cfg.lastRunAt + cfg.intervalHours * 3_600_000L;
            }
        }
        return new InspectScheduleStatus(cfg, last, nextAt);
    }

    /**
     * 立即执行一次巡检。
     *
     * <p>手动触发按点击者身份收窄：配置快照可能是管理员保存的「全部」，
     * 只按快照跑会让范围很窄的人拿到范围外资产的差异项。</p>
     */
    public InspectScheduleRun runNow(String by, boolean manual) {
        long at = now.getAsLong();
        String actor = manual
                ? (isBlank(by) ? "anonymous" : by.trim())
                : SCHEDULE_ACTOR;
        InspectScheduleRun run = new InspectScheduleRun(at, 0, "", manual, actor, 0, 0, false);
        if (!begin()) {
            return record(new InspectScheduleRun(at, 0, "上一次巡检尚未完成，本轮跳过",
                    manual, actor, 0, 0, false));
        }
        try {
            InspectScheduleConfig cfg = config;
            String who = manual ? by : cfg.lastChangedBy;
            if (isBlank(who)) {
                return record(fail(run, "配置没有记录范围来源身份，请重新保存配置"));
            }
            Optional<AuthPrincipal> principal = resolve.apply(who.trim());
            if (principal.isEmpty()) {
                return record(fail(run, "范围来源身份已不存在或已停用，请重新保存配置（身份 " + who.trim() + "）"));
            }
            ScopeSnapshot scope = cfg.scope.intersect(scopeOf(principal.get()));
            if (scope.isEmpty()) {
                return record(fail(run, "范围已收窄为空，本轮不执行；请调整范围或重新保存配置"));
            }
            List<String> allowedNodes = ScopeSnapshot.MODE_LIMITED.equals(scope.nodeMode)
                    ? scope.nodes : null;
            List<Scope.AssetScope> selectors = new ArrayList<>();
            if (ScopeSnapshot.MODE_LIMITED.equals(scope.assetMode) && scope.labels != null) {
                for (ScopeLabel l : scope.labels) {
                    selectors.add(new Scope.AssetScope(l.key(), l.value()));
                }
            }
            InspectRun result = service.run(
                    new InspectScope(cfg.type, cfg.node, cfg.keyword, cfg.fields),
                    allowedNodes, selectors, ScopeSnapshot.MODE_LIMITED.equals(scope.assetMode), actor);
            InspectScheduleRun ok = new InspectScheduleRun(at, result.id(), "", manual, actor,
                    result.assets(), result.findings(), result.truncated());
            LOG.info("周期化巡检完成 runId={} assets={} findings={} actor={} manual={}",
                    result.id(), result.assets(), result.findings(), actor, manual);
            return record(ok);
        } catch (RuntimeException e) {
            LOG.error("周期化巡检执行失败 actor={}", actor, e);
            return record(fail(run, "执行巡检失败: " + e.getMessage()));
        } finally {
            end();
        }
    }

    /** 注入模块关闭判定函数。 */
    public void setModuleGate(Predicate<String> gate) {
        this.moduleGate = gate;
    }

    /** 每分钟检查一次是否到点；启动时不立即执行（频繁重启的机器不该每次启动都跑一轮）。 */
    @Scheduled(fixedDelay = TICK_MS, initialDelay = TICK_MS)
    public void tick() {
        if (moduleDisabled()) {
            return;
        }
        InspectScheduleConfig cfg = config;
        if (!cfg.enabled) {
            return;
        }
        long interval = cfg.intervalHours * 3_600_000L;
        if (cfg.lastRunAt > 0 && now.getAsLong() - cfg.lastRunAt < interval) {
            return;
        }
        runNow("", false);
    }

    /** 判断 inspect 或 assets 模块是否被关闭。 */
    private boolean moduleDisabled() {
        Predicate<String> gate = moduleGate;
        return gate != null && (gate.test("inspect") || gate.test("assets"));
    }

    /** 构造带错误信息且未产生巡检记录的失败结果。 */
    private static InspectScheduleRun fail(InspectScheduleRun base, String error) {
        return new InspectScheduleRun(base.at(), 0, error, base.manual(), base.actor(), 0, 0, false);
    }

    /** 记录本轮运行状态并尝试落盘（落盘失败不影响返回结果）。 */
    private InspectScheduleRun record(InspectScheduleRun run) {
        synchronized (lock) {
            config.lastRunAt = run.at();
            config.lastManual = run.manual();
            config.lastError = run.error() == null ? "" : run.error();
            if (run.runId() > 0) {
                config.lastRunId = run.runId();
            }
            try {
                write(config);
            } catch (RuntimeException e) {
                // 落盘失败只影响「跨重启的去重」，不影响本轮结果。
                LOG.warn("周期化巡检状态落盘失败（下次重启可能重复执行一轮）", e);
            }
        }
        return run;
    }

    /** 序列化配置并写入配置文档。 */
    private void write(InspectScheduleConfig cfg) {
        try {
            persister.save(yaml.writeValueAsBytes(cfg), "system");
        } catch (Exception e) {
            throw new IllegalStateException("保存周期化巡检配置失败: " + e.getMessage(), e);
        }
    }

    /** 尝试获取执行权（已在执行返回 false）。 */
    private boolean begin() {
        synchronized (lock) {
            if (running) {
                return false;
            }
            running = true;
            return true;
        }
    }

    /** 释放执行权。 */
    private void end() {
        synchronized (lock) {
            running = false;
        }
    }

    /** 判断字符串是否为 null 或空白。 */
    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
