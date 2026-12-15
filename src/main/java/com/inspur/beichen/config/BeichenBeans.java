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
import com.inspur.beichen.inspect.InspectStore;
import com.inspur.beichen.report.ReportController;
import com.inspur.beichen.report.ReportGenerator;
import com.inspur.beichen.report.ReportMetrics;
import com.inspur.beichen.report.ReportScheduler;
import com.inspur.beichen.report.ReportScope;
import com.inspur.beichen.report.StoreReportAssets;
import com.inspur.beichen.report.VictoriaReportLogs;
import com.inspur.beichen.upgrade.UpgradeController;
import com.inspur.beichen.upgrade.UpgradeManager;
import com.inspur.beichen.web.BodyLimitFilter;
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

@Configuration
public class BeichenBeans {

    private static final Logger LOG = LoggerFactory.getLogger(BeichenBeans.class);
    private static final SecureRandom RANDOM = new SecureRandom();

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
                cfg.upgrade());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    @Bean
    public LegacyConfig.Auth authConfig(LegacyConfig cfg) {
        return cfg.auth();
    }

    @Bean
    public LegacyConfig.AgentAuth agentAuthConfig(LegacyConfig cfg) {
        return cfg.agentAuth();
    }

    @Bean
    public TokenService tokenService(LegacyConfig cfg) {
        return new TokenService(cfg.auth().secret());
    }

    @Bean
    public FilterRegistrationBean<AuthFilter> authFilter(AuthService auth) {
        FilterRegistrationBean<AuthFilter> reg = new FilterRegistrationBean<>(new AuthFilter(auth));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<AuditFilter> auditFilter(AuditStore audit) {
        FilterRegistrationBean<AuditFilter> reg = new FilterRegistrationBean<>(new AuditFilter(audit));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return reg;
    }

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

    @Bean
    public RemoteWriteClient remoteWriteClient(LegacyConfig cfg) {
        return new RemoteWriteClient(cfg.tsdb().addr(), cfg.tsdb().writePath(), cfg.tsdb().writeTimeout());
    }

    @Bean
    public VmQueryClient vmQueryClient(LegacyConfig cfg) {
        return new VmQueryClient(cfg.tsdb().queryAddr(), cfg.tsdb().queryPath(),
                cfg.tsdb().queryRangePath(), cfg.tsdb().queryTimeout());
    }

    /** 告警规则存 config_documents（明文 YAML），与 Go 版共用命名空间。 */
    @Bean
    public RuleStore ruleStore(ConfigDocumentStore documents) {
        return new RuleStore(
                new ConfigDocumentPersister(documents, RuleStore.NAMESPACE, null, "yaml"),
                new ConfigDocumentPersister(documents, RuleStore.SEED_NAMESPACE, null, "yaml"));
    }

    @Bean
    public AlertEventStore alertEventStore(RemoteWriteClient writer, VmQueryClient vm) {
        return new AlertEventStore(writer, vm);
    }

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

    @Bean
    public ApprovalConfigStore approvalConfigStore(ConfigDocumentStore documents) {
        return new ApprovalConfigStore(
                new ConfigDocumentPersister(documents, ApprovalConfigStore.NAMESPACE, null, "json"));
    }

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

    @Bean
    public AgentUpgradeService agentUpgradeService(NodeRegistry nodes, LegacyConfig cfg) {
        return new AgentUpgradeService(nodes, java.nio.file.Path.of(
                cfg.agentBinDir() == null || cfg.agentBinDir().isBlank() ? "./dist" : cfg.agentBinDir()),
                AgentUpgradeService.VERSION);
    }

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

    @Bean
    public K8sService k8sService(K8sLiveConfig k8sLiveConfig) {
        return new K8sService(k8sLiveConfig);
    }

    @Bean
    public ApprovalExecutor approvalExecutor(DefenseStore defense, NodeRegistry nodes, OpsService ops,
                                             AgentUpgradeService agentUpgrade, DockerService docker,
                                             K8sService k8s, UpgradeManager upgradeManager) {
        return new ApprovalExecutor(defense, nodes, ops, agentUpgrade, docker, k8s, upgradeManager);
    }

    @Bean
    public AckStore ackStore(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        return new AckStore(jdbc);
    }

    @Bean
    public NotifyStore notifyStore(ConfigDocumentStore documents, KeyMaterial keys) {
        return new NotifyStore(documents, keys);
    }

    @Bean
    public PipelineStore pipelineStore(ConfigDocumentStore documents) {
        return new PipelineStore(documents);
    }

    @Bean
    public Notifier notifier(NotifyStore notifyStore, PipelineStore pipeline,
                             GroupingStore grouping) {
        Notifier notifier = new Notifier(notifyStore);
        notifier.setPipelineStore(pipeline);
        notifier.setGroupingStore(grouping);
        return notifier;
    }

    @Bean
    public MaintenanceStore maintenanceStore(ConfigDocumentStore documents) {
        return new MaintenanceStore(documents);
    }

    @Bean
    public InhibitStore inhibitStore(ConfigDocumentStore documents) {
        return new InhibitStore(documents);
    }

    @Bean
    public GroupingStore groupingStore(ConfigDocumentStore documents) {
        return new GroupingStore(documents);
    }

    @Bean
    public AlertEvaluator alertEvaluator(RuleStore rules, NodeRegistry nodes,
                                         VmQueryClient vm, AlertEventStore events,
                                         SecurityEventQueue securityEvents, Notifier notifier,
                                         MaintenanceStore maintenance, InhibitStore inhibit,
                                         GroupingStore grouping) {
        AlertEvaluator evaluator = new AlertEvaluator(rules, nodes, vm, events,
                System::currentTimeMillis);
        evaluator.setSecurityEvents(securityEvents);
        evaluator.setEventListener(notifier);
        evaluator.setMaintenanceStore(maintenance);
        evaluator.setInhibitStore(inhibit);
        evaluator.setGroupingStore(grouping);
        evaluator.setGroupListener(batch -> notifier.acceptGroup(batch, grouping.get().headCount()));
        return evaluator;
    }

    @Bean
    public DialTaskStore dialTaskStore(ConfigDocumentStore documents) {
        return new DialTaskStore(documents);
    }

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
                                       AlertEvaluator evaluator, AlertEventStore events) {
        DialScheduler scheduler = new DialScheduler(store, new DialExecutor()::run, writer::write);
        scheduler.setSink(new DialAlertBridge(evaluator, System::currentTimeMillis, events));
        return scheduler;
    }

    @Bean
    public VictoriaLogsClient victoriaLogsClient(LegacyConfig cfg) {
        return new VictoriaLogsClient(cfg.logVictoriaLogs());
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
                                           NodeRegistry nodes) {
        return new ReportScheduler(generator, documents,
                username -> ReportScope.resolveUser(username, auth, users.getIfAvailable(), nodes),
                System::currentTimeMillis);
    }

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
                                             AuthService auth, ObjectProvider<AuthStore> users) {
        return new InspectScheduler(service, documents, username -> {
            if (!auth.enabled()) {
                return Optional.of(AuthPrincipal.superAdmin(username == null ? "" : username));
            }
            AuthStore store = users.getIfAvailable();
            if (store == null) {
                return Optional.empty();
            }
            return store.findUser(username).filter(User::enabled).map(store::expand);
        }, System::currentTimeMillis);
    }
}
