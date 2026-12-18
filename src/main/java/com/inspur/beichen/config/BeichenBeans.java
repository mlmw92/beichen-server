package com.inspur.beichen.config;

import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.alert.AlertEventStore;
import com.inspur.beichen.alert.AlertEvaluator;
import com.inspur.beichen.alert.InhibitStore;
import com.inspur.beichen.alert.MaintenanceStore;
import com.inspur.beichen.alert.GroupingStore;
import com.inspur.beichen.alert.Notifier;
import com.inspur.beichen.alert.PipelineStore;
import com.inspur.beichen.alert.NotifyStore;
import com.inspur.beichen.alert.RuleStore;
import com.inspur.beichen.alert.SecurityEventQueue;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalExecutor;
import com.inspur.beichen.approval.ApprovalGate;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.audit.AuditFilter;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.AuthService;
import com.inspur.beichen.auth.AuthStore;
import com.inspur.beichen.auth.User;
import com.inspur.beichen.inspect.InspectScheduler;
import com.inspur.beichen.inspect.InspectService;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.configdoc.KeyMaterial;
import com.inspur.beichen.alert.DialAlertBridge;
import com.inspur.beichen.dial.DialExecutor;
import com.inspur.beichen.dial.DialScheduler;
import com.inspur.beichen.dial.DialStatusService;
import com.inspur.beichen.dial.DialTaskStore;
import com.inspur.beichen.auth.TokenService;
import com.inspur.beichen.log.VictoriaLogsClient;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.AgentUpgradeService;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.container.DockerService;
import com.inspur.beichen.container.K8sLiveConfig;
import com.inspur.beichen.container.K8sService;
import com.inspur.beichen.ops.OpsFileStore;
import com.inspur.beichen.ops.OpsService;
import com.inspur.beichen.security.DefenseStore;
import com.inspur.beichen.security.SecurityStore;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.dashboard.DashboardStore;
import com.inspur.beichen.screen.ScreenConfigStore;
import com.inspur.beichen.ui.UiSettingsStore;
import com.inspur.beichen.ai.AiClient;
import com.inspur.beichen.ai.AiContextBuilder;
import com.inspur.beichen.ai.AiService;
import com.inspur.beichen.ai.AiSettingsStore;
import com.inspur.beichen.inspect.InspectStore;
import com.inspur.beichen.report.ReportController;
import com.inspur.beichen.report.ReportGenerator;
import com.inspur.beichen.report.ReportMetrics;
import com.inspur.beichen.report.ReportScheduler;
import com.inspur.beichen.report.ReportScope;
import com.inspur.beichen.report.StoreReportAssets;
import com.inspur.beichen.report.VictoriaReportLogs;
import com.inspur.beichen.retention.RetentionManager;
import com.inspur.beichen.selfmon.HttpMetricsFilter;
import com.inspur.beichen.selfmon.SelfMonitor;
import com.inspur.beichen.selfmon.SelfMonitorReporter;
import com.inspur.beichen.alert.AlertScheduler;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.web.BodyLimitFilter;
import com.inspur.beichen.web.ReadinessService;
import com.inspur.beichen.web.SystemController;
import com.inspur.beichen.upgrade.UpgradeController;
import com.inspur.beichen.upgrade.UpgradeManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** 应用装配层：集中创建配置、存储、调度器、客户端与控制器等 Bean，并注入跨模块依赖。 */
@Configuration
public class BeichenBeans {

    /** 启动日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(BeichenBeans.class);
    /** 自动生成缺失认证密钥时的随机源。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * 加载 server.yaml；启用认证但未配置 secret 时自动生成随机密钥并告警，
     * 保证服务可启动但重启后令牌/Agent 密钥会变化。
     */
    @Bean
    public LegacyConfig legacyConfig(@Value("${beichen.config-file:./server.yaml}") String path) throws IOException {
        LegacyConfig cfg = new LegacyConfigLoader().load(java.nio.file.Path.of(path));
        LegacyConfig.Auth auth = cfg.auth();
        if (auth.enabled() && isBlank(auth.secret())) {
            auth = new LegacyConfig.Auth(true, auth.username(), auth.password(), randomSecret());
            LOG.warn("auth.secret 未配置，已自动生成随机密钥（重启后登录失效，建议写入配置固定）");
        }
        LegacyConfig.AgentAuth agentAuth = cfg.agentAuth();
        if (agentAuth.enabled() && isBlank(agentAuth.secret())) {
            agentAuth = new LegacyConfig.AgentAuth(true, randomSecret());
            LOG.warn("agentAuth.secret 未配置，已自动生成随机密钥（重启会变，建议写入配置固定）");
        }
        return new LegacyConfig(cfg.listen(), cfg.tsdb(), cfg.database(), auth, agentAuth,
                cfg.logVictoriaLogs(), cfg.auditKeyFile(), cfg.webDir(), cfg.offlineTimeout(),
                cfg.agentBinDir(), cfg.agentScriptPath(), cfg.dataDir(), cfg.reportDir(),
                cfg.upgrade(), cfg.geoipFile());
    }

    /** 判断字符串是否为 null 或空白。 */
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 生成 32 字节随机密钥并转为十六进制字符串。 */
    private static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 暴露认证配置供其他 Bean 注入。 */
    @Bean
    public LegacyConfig.Auth authConfig(LegacyConfig cfg) {
        return cfg.auth();
    }

    /** 暴露 Agent 认证配置供其他 Bean 注入。 */
    @Bean
    public LegacyConfig.AgentAuth agentAuthConfig(LegacyConfig cfg) {
        return cfg.agentAuth();
    }

    /** 使用认证密钥创建 TokenService。 */
    @Bean
    public TokenService tokenService(LegacyConfig cfg) {
        return new TokenService(cfg.auth().secret());
    }

    /** 注册登录认证过滤器（高优先级，位于审计过滤器之前）。 */
    @Bean
    public FilterRegistrationBean<AuthFilter> authFilter(AuthService auth) {
        FilterRegistrationBean<AuthFilter> reg = new FilterRegistrationBean<>(new AuthFilter(auth));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    /** 注册审计过滤器，记录管理端写操作。 */
    @Bean
    public FilterRegistrationBean<AuditFilter> auditFilter(AuditStore audit) {
        FilterRegistrationBean<AuditFilter> reg = new FilterRegistrationBean<>(new AuditFilter(audit));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return reg;
    }

    /** 报告生成接口的请求体上限为日志上报上限的 4 倍（日志上限非法时回退 4MB）。 */
    @Bean
    public FilterRegistrationBean<BodyLimitFilter> reportBodyLimit(LegacyConfig cfg) {
        long logMax = cfg.logVictoriaLogs().maxBodyBytes() > 0
                ? cfg.logVictoriaLogs().maxBodyBytes() : 4L << 20;
        FilterRegistrationBean<BodyLimitFilter> reg =
                new FilterRegistrationBean<>(new BodyLimitFilter(logMax * 4));
        reg.addUrlPatterns("/api/v1/report");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 15);
        return reg;
    }

    /** 系统自监控收集器：接入节点在线统计，其余统计由各装配点注入。 */
    @Bean
    public SelfMonitor selfMonitor(NodeRegistry nodes) {
        SelfMonitor monitor = new SelfMonitor(SystemController.VERSION);
        monitor.setNodeStats(() -> {
            List<Node> all = nodes.listHostNodes();
            int online = 0;
            for (Node n : all) {
                if ("online".equals(n.status)) {
                    online++;
                }
            }
            return new int[]{online, all.size()};
        });
        return monitor;
    }

    /** HTTP 请求统计过滤器：位于过滤器链最外层，覆盖被鉴权拒绝的请求。 */
    @Bean
    public FilterRegistrationBean<HttpMetricsFilter> httpMetricsFilter(SelfMonitor monitor) {
        FilterRegistrationBean<HttpMetricsFilter> reg =
                new FilterRegistrationBean<>(new HttpMetricsFilter(monitor));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return reg;
    }

    /** 自监控指标周期上报：使用未注入监控的原始写入客户端，避免自计数。 */
    @Bean
    public SelfMonitorReporter selfMonitorReporter(LegacyConfig cfg, SelfMonitor monitor) {
        RemoteWriteClient raw = new RemoteWriteClient(cfg.tsdb().addr(), cfg.tsdb().writePath(),
                cfg.tsdb().writeTimeout());
        return new SelfMonitorReporter(monitor, raw::write);
    }

    /** 时序库写入客户端（Remote Write），写入次数计入自监控。 */
    @Bean
    public RemoteWriteClient remoteWriteClient(LegacyConfig cfg, SelfMonitor monitor) {
        RemoteWriteClient client = new RemoteWriteClient(cfg.tsdb().addr(), cfg.tsdb().writePath(),
                cfg.tsdb().writeTimeout());
        client.setMonitor(monitor);
        return client;
    }

    /** 时序库查询客户端（即时/区间查询），查询次数计入自监控。 */
    @Bean
    public VmQueryClient vmQueryClient(LegacyConfig cfg, SelfMonitor monitor) {
        VmQueryClient client = new VmQueryClient(cfg.tsdb().queryAddr(), cfg.tsdb().queryPath(),
                cfg.tsdb().queryRangePath(), cfg.tsdb().queryTimeout());
        client.setMonitor(monitor);
        return client;
    }

    /** 就绪探针检查服务：真实探测时序库、状态库与告警评估节拍。 */
    @Bean
    public ReadinessService readinessService(LegacyConfig cfg, VmQueryClient vm,
                                             javax.sql.DataSource dataSource, SelfMonitor monitor) {
        return new ReadinessService(cfg, vm, dataSource, monitor);
    }

    /** 数据保留策略管理器：策略存 config_documents 命名空间 retention。 */
    @Bean
    public RetentionManager retentionManager(ConfigDocumentStore documents, AckStore acks,
                                             ReportGenerator reports, AuditStore audit,
                                             SecurityStore security, LegacyConfig cfg) {
        String tsdbAddr = cfg.tsdb() == null || cfg.tsdb().addr() == null ? "" : cfg.tsdb().addr();
        String logsBackend = cfg.logVictoriaLogs() != null && cfg.logVictoriaLogs().enabled()
                ? "victorialogs" : "";
        return new RetentionManager(documents, acks, reports, audit, security, tsdbAddr, logsBackend);
    }

    /** IP 地理库：默认加载 {@code <dataDir>/geoip/ip2region_v4.xdb}，缺失时回退内置库。 */
    @Bean
    public com.inspur.beichen.nginxaccess.GeoDb geoDb(LegacyConfig cfg) {
        String path = cfg.geoipFile();
        if (path == null || path.isBlank()) {
            path = LegacyConfig.defaultGeoipFile(cfg.dataDir());
        }
        return new com.inspur.beichen.nginxaccess.GeoDb(path);
    }

    /** 地理编码器：对 IP 做归属地映射与位置压缩。 */
    @Bean
    public com.inspur.beichen.nginxaccess.Geo geo(com.inspur.beichen.nginxaccess.GeoDb db) {
        return new com.inspur.beichen.nginxaccess.Geo(db);
    }

    /** 服务器所在地自动探测器（惰性探测并缓存结果）。 */
    @Bean
    public com.inspur.beichen.nginxaccess.ServerLocationDetector serverLocationDetector(
            com.inspur.beichen.nginxaccess.GeoDb db) {
        return new com.inspur.beichen.nginxaccess.ServerLocationDetector(db);
    }

    /** Nginx 访问日志聚合窗口（TTL 1 小时）。 */
    @Bean
    public com.inspur.beichen.nginxaccess.NginxAccessWindow nginxAccessWindow(
            com.inspur.beichen.nginxaccess.Geo geo) {
        return new com.inspur.beichen.nginxaccess.NginxAccessWindow(geo, java.time.Duration.ofHours(1));
    }

    /** 告警规则存 config_documents（明文 YAML），与 Go 版共用命名空间。 */
    @Bean
    public RuleStore ruleStore(ConfigDocumentStore documents) {
        return new RuleStore(
                new ConfigDocumentPersister(documents, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(documents, RuleStore.SEED_NAMESPACE, null, "yaml"));
    }

    /** 告警事件存储：事件写入时序库并支持查询。 */
    @Bean
    public AlertEventStore alertEventStore(RemoteWriteClient writer, VmQueryClient vm) {
        return new AlertEventStore(writer, vm);
    }

    /** 安全事件内存队列，供告警评估器消费 Agent 上报的安全事件。 */
    @Bean
    public SecurityEventQueue securityEventQueue() {
        return new SecurityEventQueue();
    }

    /** 安全事件/基线/护栏风险/防护状态存 config_documents（明文 JSON），与 Go 版共用命名空间。 */
    @Bean
    public SecurityStore securityStore(ConfigDocumentStore documents) {
        return new SecurityStore(documents);
    }

    /** 受控 fail2ban 防护任务存 config_documents（明文 JSON），与 Go 版共用命名空间。 */
    @Bean
    public DefenseStore defenseStore(ConfigDocumentStore documents) {
        return new DefenseStore(documents);
    }

    /** 审批单与审批配置存 config_documents（明文 JSON），与 Go 版共用命名空间。 */
    @Bean
    public ApprovalStore approvalStore(ConfigDocumentStore documents) {
        return new ApprovalStore(
                new ConfigDocumentPersister(documents, ApprovalStore.NAMESPACE, null, "json"));
    }

    /** 审批配置存储（TTL、需要审批的操作等）。 */
    @Bean
    public ApprovalConfigStore approvalConfigStore(ConfigDocumentStore documents) {
        return new ApprovalConfigStore(
                new ConfigDocumentPersister(documents, ApprovalConfigStore.NAMESPACE, null, "json"));
    }

    /** 审批门禁：判断操作是否需要审批并记录审批审计。 */
    @Bean
    public ApprovalGate approvalGate(ApprovalStore store, ApprovalConfigStore config, AuditStore audit) {
        return new ApprovalGate(store, config, audit);
    }

    /**
     * 文件分发内容与索引存 config_documents：索引 {@code ops_files}，内容
     * {@code ops_file_content:<ref>}（配置主密钥时 AES-GCM 加密）。
     */
    @Bean
    public OpsFileStore opsFileStore(ConfigDocumentStore documents, KeyMaterial keys) {
        return new OpsFileStore(documents, keys.masterKey());
    }

    /** Agent 升级服务：从 agentBinDir 分发二进制并下发升级任务。 */
    @Bean
    public AgentUpgradeService agentUpgradeService(NodeRegistry nodes, LegacyConfig cfg) {
        return new AgentUpgradeService(nodes, java.nio.file.Path.of(
                cfg.agentBinDir() == null || cfg.agentBinDir().isBlank() ? "./dist" : cfg.agentBinDir()),
                AgentUpgradeService.VERSION);
    }

    /** Docker 管理面服务：按节点连接 Docker API 执行查询与受控操作。 */
    @Bean
    public DockerService dockerService(NodeRegistry nodes) {
        return new DockerService(nodes);
    }

    /** K8s 直连凭据文件：<dataDir>/k8s-live.yaml，每次查询时读取。 */
    @Bean
    public K8sLiveConfig k8sLiveConfig(LegacyConfig cfg) {
        return new K8sLiveConfig(java.nio.file.Path.of(
                cfg.dataDir() == null || cfg.dataDir().isBlank()
                        ? LegacyConfig.DEFAULT_DATA_DIR : cfg.dataDir(),
                "k8s-live.yaml"));
    }

    /** K8s 管理面服务：读取 k8s-live 凭据并执行集群查询与受控操作。 */
    @Bean
    public K8sService k8sService(K8sLiveConfig k8sLiveConfig) {
        return new K8sService(k8sLiveConfig);
    }

    /** 审批执行器：把已通过的审批单分发到防护、运维、升级、容器等具体执行器。 */
    @Bean
    public ApprovalExecutor approvalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                                             AgentUpgradeService agentUpgrade, DockerService docker,
                                             K8sService k8s, UpgradeManager upgradeManager) {
        return new ApprovalExecutor(defense, nodes, ops, agentUpgrade, docker, k8s, upgradeManager);
    }

    /** 告警认领/处理状态存储（状态库表 alert_acks）。 */
    @Bean
    public AckStore ackStore(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        return new AckStore(jdbc);
    }

    /** 通知渠道配置存储（敏感字段使用主密钥加密）。 */
    @Bean
    public NotifyStore notifyStore(ConfigDocumentStore documents, KeyMaterial keys) {
        return new NotifyStore(documents, keys);
    }

    /** 告警通知管道配置存储（重标记、富化、模板）。 */
    @Bean
    public PipelineStore pipelineStore(ConfigDocumentStore documents) {
        return new PipelineStore(documents);
    }

    /** 通知发送器：装配渠道配置、管道、分组配置与自监控统计。 */
    @Bean
    public Notifier notifier(NotifyStore notifyStore, PipelineStore pipeline,
                             GroupingStore grouping, SelfMonitor monitor) {
        Notifier notifier = new Notifier(notifyStore);
        notifier.setPipelineStore(pipeline);
        notifier.setGroupingStore(grouping);
        notifier.setMonitor(monitor);
        return notifier;
    }

    /** 维护窗口配置存储。 */
    @Bean
    public MaintenanceStore maintenanceStore(ConfigDocumentStore documents) {
        return new MaintenanceStore(documents);
    }

    /** 告警抑制规则存储。 */
    @Bean
    public InhibitStore inhibitStore(ConfigDocumentStore documents) {
        return new InhibitStore(documents);
    }

    /** 告警分组配置存储。 */
    @Bean
    public GroupingStore groupingStore(ConfigDocumentStore documents) {
        return new GroupingStore(documents);
    }

    /** 告警评估器：装配安全事件队列、通知监听、维护窗口、抑制与分组依赖。 */
    @Bean
    public AlertEvaluator alertEvaluator(RuleStore rules, NodeRegistry nodes,
                                         VmQueryClient vm, AlertEventStore events,
                                         SecurityEventQueue securityEvents, Notifier notifier,
                                         MaintenanceStore maintenance, InhibitStore inhibit,
                                         GroupingStore grouping, SelfMonitor monitor) {
        AlertEvaluator evaluator = new AlertEvaluator(rules, nodes, vm, events,
                System::currentTimeMillis);
        evaluator.setSecurityEvents(securityEvents);
        evaluator.setEventListener(notifier);
        evaluator.setMaintenanceStore(maintenance);
        evaluator.setInhibitStore(inhibit);
        evaluator.setGroupingStore(grouping);
        evaluator.setGroupListener(batch -> notifier.acceptGroup(batch, grouping.get().headCount()));
        evaluator.setEvalObserver(monitor::addEval);
        monitor.setEvalIntervalSeconds(AlertScheduler.INTERVAL_MS / 1000);
        monitor.setAlertStats(evaluator::activeCounts);
        return evaluator;
    }

    /** 拨测任务存储（与 Go 版共用 dialtest 配置文档）。 */
    @Bean
    public DialTaskStore dialTaskStore(ConfigDocumentStore documents) {
        return new DialTaskStore(documents);
    }

    /** 拨测公开状态服务：聚合最新结果供状态页展示。 */
    @Bean
    public DialStatusService dialStatusService(DialTaskStore store, VmQueryClient vm) {
        return new DialStatusService(store, vm, System::currentTimeMillis);
    }

    /**
     * 服务拨测调度：任务配置与 Go 版共用 {@code dialtest} 配置文档；
     * 结果指标写入时序库，状态跃迁通过 DialAlertBridge 进入统一告警中心。
     */
    @Bean
    public DialScheduler dialScheduler(DialTaskStore store, RemoteWriteClient writer,
                                       AlertEvaluator evaluator, AlertEventStore events,
                                       UiSettingsStore uiSettings) {
        DialScheduler scheduler = new DialScheduler(store, new DialExecutor()::run, writer::write);
        scheduler.setSink(new DialAlertBridge(evaluator, System::currentTimeMillis, events));
        scheduler.setModuleGate(uiSettings::disabled);
        return scheduler;
    }

    /** UI 品牌与模块开关存储（命名空间 ui，明文 YAML，与 Go 版共用；旧版 ui_settings 自动迁移）。 */
    @Bean
    public UiSettingsStore uiSettingsStore(ConfigDocumentStore documents, KeyMaterial keys) {
        return new UiSettingsStore(documents, keys.masterKey());
    }

    /** 数据大屏配置存储（命名空间 screen，明文 YAML，与 Go 版共用）。 */
    @Bean
    public ScreenConfigStore screenConfigStore(ConfigDocumentStore documents) {
        return new ScreenConfigStore(documents);
    }

    /** AI 助手配置存储（命名空间 ai，使用主密钥加密保存，与 Go 版共用）。 */
    @Bean
    public AiSettingsStore aiSettingsStore(ConfigDocumentStore documents, KeyMaterial keys) {
        return new AiSettingsStore(documents, keys.masterKey());
    }

    /** OpenAI 兼容模型客户端。 */
    @Bean
    public AiClient aiClient() {
        return new AiClient();
    }

    /** AI 上下文摘要构建器：汇总可见节点、活跃告警与拨测异常。 */
    @Bean
    public AiContextBuilder aiContextBuilder(NodeRegistry nodes, AlertEventStore events, DialTaskStore dialTasks) {
        return new AiContextBuilder(nodes, events, dialTasks);
    }

    /** AI 助手服务：态势分析与运维问答。 */
    @Bean
    public AiService aiService(AiSettingsStore store, AiClient client, AiContextBuilder context) {
        return new AiService(store, client, context);
    }

    /** VictoriaLogs 日志客户端（写入与查询）。 */
    @Bean
    public VictoriaLogsClient victoriaLogsClient(LegacyConfig cfg) {
        return new VictoriaLogsClient(cfg.logVictoriaLogs());
    }

    /** 自定义仪表盘配置存 config_documents（明文 YAML），与 Go 版共用命名空间 dashboards。 */
    @Bean
    public DashboardStore dashboardStore(ConfigDocumentStore documents) {
        return new DashboardStore(documents);
    }

    /** 巡检报告生成器：报告目录默认取 {@code <dataDir>/reports}，可通过 reportDir 覆盖。 */
    @Bean
    public ReportGenerator reportGenerator(NodeRegistry nodes, VmQueryClient vm, SecurityStore securityStore,
                                           AssetStore assets, InspectStore inspect, VictoriaLogsClient logs,
                                           LegacyConfig cfg) {
        String dir = cfg.reportDir() == null || cfg.reportDir().isBlank()
                ? LegacyConfig.defaultReportDir(cfg.dataDir()) : cfg.reportDir();
        ReportGenerator generator = new ReportGenerator(nodes, new ReportMetrics.VmReportMetrics(vm),
                securityStore, java.nio.file.Path.of(dir));
        generator.setAssets(new StoreReportAssets(assets, inspect));
        generator.setLogs(new VictoriaReportLogs(logs));
        return generator;
    }

    /** 报告周期化调度：定时路径按保存者/触发者回查身份折算范围（fail-closed）。 */
    @Bean
    public ReportScheduler reportScheduler(ReportGenerator generator, ConfigDocumentStore documents,
                                           AuthService auth, ObjectProvider<AuthStore> users,
                                           NodeRegistry nodes, UiSettingsStore uiSettings) {
        ReportScheduler scheduler = new ReportScheduler(generator, documents,
                username -> ReportScope.resolveUser(username, auth, users.getIfAvailable(), nodes),
                System::currentTimeMillis);
        scheduler.setModuleGate(uiSettings::disabled);
        return scheduler;
    }

    /** 巡检报告接口控制器。 */
    @Bean
    public ReportController reportController(ReportGenerator generator, ReportScheduler scheduler,
                                             NodeRegistry nodes) {
        return new ReportController(generator, scheduler, nodes);
    }

    /**
     * 系统升级管理器：默认启用，工作目录默认 {@code <dataDir>/upgrades}。
     * 禁用时返回 disabled 实例，接口统一返回 503/空列表（与 Go 版 upgrader=nil 一致）。
     */
    @Bean
    public UpgradeManager upgradeManager(LegacyConfig cfg,
                                         @Value("${beichen.config-file:./server.yaml}") String configPath) {
        LegacyConfig.Upgrade uc = cfg.upgrade();
        if (uc == null || !uc.enabled()) {
            return UpgradeManager.disabled();
        }
        String webDir = isBlank(cfg.webDir()) ? "/etc/monitor-server/web" : cfg.webDir();
        String agentBin = isBlank(cfg.agentBinDir()) ? "./dist" : cfg.agentBinDir();
        String script = isBlank(cfg.agentScriptPath()) ? "./deploy/agent-install.sh" : cfg.agentScriptPath();
        String dir = isBlank(uc.dir()) ? LegacyConfig.defaultUpgradeDir(cfg.dataDir()) : uc.dir();
        String binDir = isBlank(uc.binDir()) ? "/usr/local/bin" : uc.binDir();
        String service = isBlank(uc.service()) ? "monitor-server.service" : uc.service();
        // 未显式配置的目录回退到与 Go 版一致的默认值；serverConfigPath 固定为当前加载的配置文件
        return new UpgradeManager(new UpgradeManager.Config(
                Path.of(dir), Path.of(binDir), Path.of(webDir), Path.of(agentBin), Path.of(script),
                uc.backupKeep(), uc.useSystemd(), service, AgentUpgradeService.VERSION,
                Path.of(configPath), List.of()));
    }

    /** 系统升级接口控制器：装配升级管理器与审批门禁（apply/rollback-to 走双人复核）。 */
    @Bean
    public UpgradeController upgradeController(UpgradeManager upgradeManager, ApprovalGate approvalGate) {
        return new UpgradeController(upgradeManager, approvalGate);
    }

    /**
     * 周期化巡检调度：范围折算需要身份仓库与节点管理器，因此在装配层注入解析器；
     * 未启用认证时没有身份与范围概念，一律按全局处理（与鉴权兼容策略同取向）。
     */
    @Bean
    public InspectScheduler inspectScheduler(InspectService service, ConfigDocumentStore documents,
                                             AuthService auth, ObjectProvider<AuthStore> users,
                                             UiSettingsStore uiSettings) {
        InspectScheduler scheduler = new InspectScheduler(service, documents, username -> {
            if (!auth.enabled()) {
                return Optional.of(AuthPrincipal.superAdmin(username == null ? "" : username));
            }
            AuthStore store = users.getIfAvailable();
            if (store == null) {
                return Optional.empty();
            }
            return store.findUser(username).filter(User::enabled).map(store::expand);
        }, System::currentTimeMillis);
        scheduler.setModuleGate(uiSettings::disabled);
        return scheduler;
    }
}
