package com.inspur.beichen.config;

import java.nio.file.Path;

/**
 * 服务端主配置（对应 server.yaml），字段与英招 Go 版配置保持兼容。
 *
 * @param listen            监听地址（默认 :8080）
 * @param tsdb              时序库连接配置
 * @param database          状态库连接配置
 * @param auth              管理端登录认证配置
 * @param agentAuth         Agent 上行与下载认证配置
 * @param logVictoriaLogs   日志后端配置（addr 为空表示未启用）
 * @param auditKeyFile      审计链密钥文件路径
 * @param webDir            Vue 前端构建产物目录
 * @param offlineTimeout    节点离线判定阈值（秒）
 * @param agentBinDir       Agent 二进制分发目录
 * @param agentScriptPath   Agent 安装脚本路径
 * @param dataDir           数据目录
 * @param reportDir         巡检报告输出目录
 * @param upgrade           系统升级模块配置
 * @param geoipFile         IP 地理库（ip2region v4 xdb）覆盖文件路径
 */
public record LegacyConfig(
        String listen,
        Tsdb tsdb,
        Database database,
        Auth auth,
        AgentAuth agentAuth,
        LogVictoriaLogs logVictoriaLogs,
        String auditKeyFile,
        String webDir,
        int offlineTimeout,
        String agentBinDir,
        String agentScriptPath,
        String dataDir,
        String reportDir,
        Upgrade upgrade,
        String geoipFile) {

    public static final String DEFAULT_DATA_DIR = "/var/lib/monitor-server";

    /** 审计链密钥默认路径，与英招 Go 版默认配置一致。 */
    public static final String DEFAULT_AUDIT_KEY_FILE = "/etc/monitor-server/audit.key";

    /** IP 地理库覆盖文件默认路径：{@code <dataDir>/geoip/ip2region_v4.xdb}。 */
    public static String defaultGeoipFile(String dataDir) {
        String base = dataDir == null || dataDir.isBlank() ? DEFAULT_DATA_DIR : dataDir;
        return Path.of(base, "geoip", "ip2region_v4.xdb").toString();
    }

    /** 报告文件默认目录：{@code <dataDir>/reports}。 */
    public static String defaultReportDir(String dataDir) {
        String base = dataDir == null || dataDir.isBlank() ? DEFAULT_DATA_DIR : dataDir;
        return Path.of(base, "reports").toString();
    }

    /** 升级工作目录默认值：{@code <dataDir>/upgrades}。 */
    public static String defaultUpgradeDir(String dataDir) {
        String base = dataDir == null || dataDir.isBlank() ? DEFAULT_DATA_DIR : dataDir;
        return Path.of(base, "upgrades").toString();
    }

    /** 升级模块默认配置，与英招 Go 版默认值一致。 */
    public static Upgrade defaultUpgrade(String dataDir) {
        return new Upgrade(true, defaultUpgradeDir(dataDir), "/usr/local/bin", 3, true,
                "monitor-server.service");
    }

    /** 精简构造器：日志、审计、界面与 Agent 分发使用默认值。 */
    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth) {
        this(listen, tsdb, database, auth, agentAuth,
                new LogVictoriaLogs("", 10, 30, 4L << 20, 1L << 20), "", "", 60,
                "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR),
                defaultGeoipFile(DEFAULT_DATA_DIR));
    }

    /** 指定日志与离线阈值的构造器：Agent 分发、数据目录、报告与升级使用默认值。 */
    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR),
                defaultGeoipFile(DEFAULT_DATA_DIR));
    }

    /** 追加 Agent 分发目录与脚本路径的构造器。 */
    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR),
                defaultGeoipFile(DEFAULT_DATA_DIR));
    }

    /** 追加 dataDir 的构造器：报告目录与升级目录由其派生默认值。 */
    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath,
                        String dataDir) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, dataDir,
                defaultReportDir(dataDir), defaultUpgrade(dataDir), defaultGeoipFile(dataDir));
    }

    /** 追加 reportDir 的构造器：升级配置使用默认值。 */
    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath,
                        String dataDir, String reportDir) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, dataDir, reportDir,
                defaultUpgrade(dataDir), defaultGeoipFile(dataDir));
    }

    /**
     * 时序库配置。
     *
     * @param backend        后端类型（默认 victoriametrics）
     * @param addr           写入地址
     * @param queryAddr      查询地址（缺省同 addr）
     * @param writePath      写入路径
     * @param queryPath      即时查询路径
     * @param queryRangePath 区间查询路径
     * @param writeTimeout   写入超时（秒）
     * @param queryTimeout   查询超时（秒）
     */
    public record Tsdb(String backend, String addr, String queryAddr,
                       String writePath, String queryPath, String queryRangePath,
                       int writeTimeout, int queryTimeout) {
    }

    /**
     * 状态库（关系库）配置。
     *
     * @param driver                 数据库驱动（当前仅支持 mysql）
     * @param dsn                    Go 风格 DSN 或 jdbc URL
     * @param maxOpenConns           连接池最大连接数
     * @param maxIdleConns           连接池最小空闲连接数
     * @param connMaxLifetimeSeconds 连接最长存活时间（秒）
     * @param masterKeyFile          配置文档加密主密钥文件
     */
    public record Database(String driver, String dsn, int maxOpenConns,
                           int maxIdleConns, int connMaxLifetimeSeconds, String masterKeyFile) {
    }

    /**
     * 管理端认证配置。
     *
     * @param enabled  是否启用登录认证
     * @param username 初始管理员用户名
     * @param secret   Token 签名密钥（为空时启动自动生成随机值）
     */
    public record Auth(boolean enabled, String username, String password, String secret) {
    }

    /**
     * Agent 认证配置。
     *
     * @param enabled 是否要求 Agent 上行与下载携带密钥
     * @param secret  Agent 共享密钥（为空时启动自动生成随机值）
     */
    public record AgentAuth(boolean enabled, String secret) {
    }

    /**
     * VictoriaLogs 日志后端配置。
     *
     * @param addr           VictoriaLogs 地址，空表示不启用日志模块
     * @param writeTimeout   写入超时（秒）
     * @param queryTimeout   查询超时（秒）
     * @param maxBodyBytes   单次日志上报体上限
     * @param uploadRateBps  日志上传限速（字节/秒）
     */
    public record LogVictoriaLogs(String addr, int writeTimeout, int queryTimeout,
                                  long maxBodyBytes, long uploadRateBps) {
        /** 是否配置了日志后端地址。 */
        public boolean enabled() {
            return addr != null && !addr.isBlank();
        }
    }

    /**
     * 系统升级模块配置，与英招 server.yaml 的 {@code upgrade} 段对应。
     *
     * @param enabled    是否启用升级功能（默认 true）
     * @param dir        升级工作目录（默认 {@code <dataDir>/upgrades}）
     * @param binDir     server 二进制目录（默认 /usr/local/bin）
     * @param backupKeep 保留的备份份数（默认 3）
     * @param useSystemd 是否允许通过 systemctl 重启（默认 true）
     * @param service    systemd 服务名（默认 monitor-server.service）
     */
    public record Upgrade(boolean enabled, String dir, String binDir, int backupKeep,
                          boolean useSystemd, String service) {
    }
}
