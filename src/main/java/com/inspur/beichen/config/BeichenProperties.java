package com.inspur.beichen.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml 中 {@code beichen} 段的配置属性绑定对象。
 * 字段默认值与派生目录规则集中在 {@link #toServerConfig()} 中处理。
 */
@ConfigurationProperties(prefix = "beichen")
public class BeichenProperties {

    /** 时序库配置。 */
    private Tsdb tsdb = new Tsdb();
    /** 状态库配置。 */
    private Database database = new Database();
    /** 管理端登录认证配置。 */
    private Auth auth = new Auth();
    /** Agent 认证配置。 */
    private AgentAuth agentAuth = new AgentAuth();
    /** 日志后端配置。 */
    private LogVictoriaLogs logVictoriaLogs = new LogVictoriaLogs();
    /** 审计链密钥文件路径。 */
    private String auditKeyFile = ServerConfig.DEFAULT_AUDIT_KEY_FILE;
    /** 前端构建产物目录。 */
    private String webDir = "";
    /** 节点离线判定阈值（秒）。 */
    private int offlineTimeout = 60;
    /** Agent 二进制分发目录。 */
    private String agentBinDir = "./dist";
    /** Agent 安装脚本路径。 */
    private String agentScriptPath = "./deploy/agent-install.sh";
    /** 运行时数据目录。 */
    private String dataDir = ServerConfig.DEFAULT_DATA_DIR;
    /** 巡检报告输出目录（为空时取 dataDir/reports）。 */
    private String reportDir = "";
    /** 系统升级配置。 */
    private Upgrade upgrade = new Upgrade();
    /** IP 地理库覆盖文件路径（为空时取 dataDir/geoip/ip2region_v4.xdb）。 */
    private String geoipFile = "";
    /** 升级前需要备份的自身配置文件路径（外部 application.yml）。 */
    private String selfConfigPath = "/etc/monitor-server/application.yml";

    /**
     * 校验必填项并转换为不可变运行时配置；派生目录与默认值在此统一补齐。
     */
    public ServerConfig toServerConfig() {
        if (database.getDsn() == null || database.getDsn().isBlank()) {
            throw new IllegalStateException("beichen.database.dsn 不能为空");
        }
        if (tsdb.getAddr() == null || tsdb.getAddr().isBlank()) {
            throw new IllegalStateException("beichen.tsdb.addr 不能为空");
        }
        String baseDataDir = blankToDefault(dataDir, ServerConfig.DEFAULT_DATA_DIR);
        String queryAddr = blankToDefault(tsdb.getQueryAddr(), tsdb.getAddr());
        String resolvedReportDir = blankToDefault(reportDir, ServerConfig.defaultReportDir(baseDataDir));
        String resolvedGeoip = blankToDefault(geoipFile, ServerConfig.defaultGeoipFile(baseDataDir));
        ServerConfig.Upgrade defaultUpgrade = ServerConfig.defaultUpgrade(baseDataDir);
        ServerConfig.Upgrade resolvedUpgrade = new ServerConfig.Upgrade(
                upgrade.isEnabled(),
                blankToDefault(upgrade.getDir(), defaultUpgrade.dir()),
                blankToDefault(upgrade.getBinDir(), defaultUpgrade.binDir()),
                upgrade.getBackupKeep(),
                upgrade.isUseSystemd(),
                blankToDefault(upgrade.getService(), defaultUpgrade.service()));
        return new ServerConfig(
                new ServerConfig.Tsdb(
                        blankToDefault(tsdb.getBackend(), "victoriametrics"),
                        tsdb.getAddr(),
                        queryAddr,
                        blankToDefault(tsdb.getWritePath(), "/api/v1/write"),
                        blankToDefault(tsdb.getQueryPath(), "/api/v1/query"),
                        blankToDefault(tsdb.getQueryRangePath(), "/api/v1/query_range"),
                        tsdb.getWriteTimeout(),
                        tsdb.getQueryTimeout()),
                new ServerConfig.Database(
                        blankToDefault(database.getDriver(), "mysql"),
                        database.getDsn(),
                        database.getMaxOpenConns(),
                        database.getMaxIdleConns(),
                        database.getConnMaxLifetimeSeconds(),
                        blankToDefault(database.getMasterKeyFile(), "")),
                new ServerConfig.Auth(
                        auth.isEnabled(),
                        blankToDefault(auth.getUsername(), ""),
                        blankToDefault(auth.getPassword(), ""),
                        blankToDefault(auth.getSecret(), "")),
                new ServerConfig.AgentAuth(
                        agentAuth.isEnabled(),
                        blankToDefault(agentAuth.getSecret(), "")),
                new ServerConfig.LogVictoriaLogs(
                        blankToDefault(logVictoriaLogs.getAddr(), ""),
                        logVictoriaLogs.getWriteTimeout(),
                        logVictoriaLogs.getQueryTimeout(),
                        logVictoriaLogs.getMaxBodyBytes(),
                        logVictoriaLogs.getUploadRateBps()),
                blankToDefault(auditKeyFile, ServerConfig.DEFAULT_AUDIT_KEY_FILE),
                blankToDefault(webDir, ""),
                offlineTimeout,
                blankToDefault(agentBinDir, "./dist"),
                blankToDefault(agentScriptPath, "./deploy/agent-install.sh"),
                baseDataDir,
                resolvedReportDir,
                resolvedUpgrade,
                resolvedGeoip);
    }

    /** 空白字符串回退到默认值。 */
    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    public Tsdb getTsdb() {
        return tsdb;
    }

    public void setTsdb(Tsdb tsdb) {
        this.tsdb = tsdb;
    }

    public Database getDatabase() {
        return database;
    }

    public void setDatabase(Database database) {
        this.database = database;
    }

    public Auth getAuth() {
        return auth;
    }

    public void setAuth(Auth auth) {
        this.auth = auth;
    }

    public AgentAuth getAgentAuth() {
        return agentAuth;
    }

    public void setAgentAuth(AgentAuth agentAuth) {
        this.agentAuth = agentAuth;
    }

    public LogVictoriaLogs getLogVictoriaLogs() {
        return logVictoriaLogs;
    }

    public void setLogVictoriaLogs(LogVictoriaLogs logVictoriaLogs) {
        this.logVictoriaLogs = logVictoriaLogs;
    }

    public String getAuditKeyFile() {
        return auditKeyFile;
    }

    public void setAuditKeyFile(String auditKeyFile) {
        this.auditKeyFile = auditKeyFile;
    }

    public String getWebDir() {
        return webDir;
    }

    public void setWebDir(String webDir) {
        this.webDir = webDir;
    }

    public int getOfflineTimeout() {
        return offlineTimeout;
    }

    public void setOfflineTimeout(int offlineTimeout) {
        this.offlineTimeout = offlineTimeout;
    }

    public String getAgentBinDir() {
        return agentBinDir;
    }

    public void setAgentBinDir(String agentBinDir) {
        this.agentBinDir = agentBinDir;
    }

    public String getAgentScriptPath() {
        return agentScriptPath;
    }

    public void setAgentScriptPath(String agentScriptPath) {
        this.agentScriptPath = agentScriptPath;
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getReportDir() {
        return reportDir;
    }

    public void setReportDir(String reportDir) {
        this.reportDir = reportDir;
    }

    public Upgrade getUpgrade() {
        return upgrade;
    }

    public void setUpgrade(Upgrade upgrade) {
        this.upgrade = upgrade;
    }

    public String getGeoipFile() {
        return geoipFile;
    }

    public void setGeoipFile(String geoipFile) {
        this.geoipFile = geoipFile;
    }

    public String getSelfConfigPath() {
        return selfConfigPath;
    }

    public void setSelfConfigPath(String selfConfigPath) {
        this.selfConfigPath = selfConfigPath;
    }

    /** 时序库配置属性。 */
    public static class Tsdb {
        /** 后端类型。 */
        private String backend = "victoriametrics";
        /** 写入地址。 */
        private String addr = "";
        /** 查询地址（为空时取 addr）。 */
        private String queryAddr = "";
        /** 写入路径。 */
        private String writePath = "/api/v1/write";
        /** 即时查询路径。 */
        private String queryPath = "/api/v1/query";
        /** 区间查询路径。 */
        private String queryRangePath = "/api/v1/query_range";
        /** 写入超时（秒）。 */
        private int writeTimeout = 10;
        /** 查询超时（秒）。 */
        private int queryTimeout = 30;

        public String getBackend() {
            return backend;
        }

        public void setBackend(String backend) {
            this.backend = backend;
        }

        public String getAddr() {
            return addr;
        }

        public void setAddr(String addr) {
            this.addr = addr;
        }

        public String getQueryAddr() {
            return queryAddr;
        }

        public void setQueryAddr(String queryAddr) {
            this.queryAddr = queryAddr;
        }

        public String getWritePath() {
            return writePath;
        }

        public void setWritePath(String writePath) {
            this.writePath = writePath;
        }

        public String getQueryPath() {
            return queryPath;
        }

        public void setQueryPath(String queryPath) {
            this.queryPath = queryPath;
        }

        public String getQueryRangePath() {
            return queryRangePath;
        }

        public void setQueryRangePath(String queryRangePath) {
            this.queryRangePath = queryRangePath;
        }

        public int getWriteTimeout() {
            return writeTimeout;
        }

        public void setWriteTimeout(int writeTimeout) {
            this.writeTimeout = writeTimeout;
        }

        public int getQueryTimeout() {
            return queryTimeout;
        }

        public void setQueryTimeout(int queryTimeout) {
            this.queryTimeout = queryTimeout;
        }
    }

    /** 状态库配置属性。 */
    public static class Database {
        /** 数据库驱动。 */
        private String driver = "mysql";
        /** 连接串（JDBC URL 或 MySQL DSN）。 */
        private String dsn = "";
        /** 连接池最大连接数。 */
        private int maxOpenConns = 20;
        /** 连接池最小空闲连接数。 */
        private int maxIdleConns = 10;
        /** 连接最长存活时间（秒）。 */
        private int connMaxLifetimeSeconds = 1800;
        /** 配置文档加密主密钥文件。 */
        private String masterKeyFile = "";

        public String getDriver() {
            return driver;
        }

        public void setDriver(String driver) {
            this.driver = driver;
        }

        public String getDsn() {
            return dsn;
        }

        public void setDsn(String dsn) {
            this.dsn = dsn;
        }

        public int getMaxOpenConns() {
            return maxOpenConns;
        }

        public void setMaxOpenConns(int maxOpenConns) {
            this.maxOpenConns = maxOpenConns;
        }

        public int getMaxIdleConns() {
            return maxIdleConns;
        }

        public void setMaxIdleConns(int maxIdleConns) {
            this.maxIdleConns = maxIdleConns;
        }

        public int getConnMaxLifetimeSeconds() {
            return connMaxLifetimeSeconds;
        }

        public void setConnMaxLifetimeSeconds(int connMaxLifetimeSeconds) {
            this.connMaxLifetimeSeconds = connMaxLifetimeSeconds;
        }

        public String getMasterKeyFile() {
            return masterKeyFile;
        }

        public void setMasterKeyFile(String masterKeyFile) {
            this.masterKeyFile = masterKeyFile;
        }
    }

    /** 管理端认证配置属性。 */
    public static class Auth {
        /** 是否启用登录认证。 */
        private boolean enabled = false;
        /** 初始管理员用户名。 */
        private String username = "";
        /** 初始管理员密码哈希。 */
        private String password = "";
        /** Token 签名密钥。 */
        private String secret = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }
    }

    /** Agent 认证配置属性。 */
    public static class AgentAuth {
        /** 是否启用 Agent 认证。 */
        private boolean enabled = false;
        /** Agent 共享密钥。 */
        private String secret = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }
    }

    /** VictoriaLogs 配置属性。 */
    public static class LogVictoriaLogs {
        /** 日志后端地址，空表示不启用。 */
        private String addr = "";
        /** 写入超时（秒）。 */
        private int writeTimeout = 10;
        /** 查询超时（秒）。 */
        private int queryTimeout = 30;
        /** 单次上报体上限。 */
        private long maxBodyBytes = 4L << 20;
        /** 上传限速（字节/秒）。 */
        private long uploadRateBps = 1L << 20;

        public String getAddr() {
            return addr;
        }

        public void setAddr(String addr) {
            this.addr = addr;
        }

        public int getWriteTimeout() {
            return writeTimeout;
        }

        public void setWriteTimeout(int writeTimeout) {
            this.writeTimeout = writeTimeout;
        }

        public int getQueryTimeout() {
            return queryTimeout;
        }

        public void setQueryTimeout(int queryTimeout) {
            this.queryTimeout = queryTimeout;
        }

        public long getMaxBodyBytes() {
            return maxBodyBytes;
        }

        public void setMaxBodyBytes(long maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
        }

        public long getUploadRateBps() {
            return uploadRateBps;
        }

        public void setUploadRateBps(long uploadRateBps) {
            this.uploadRateBps = uploadRateBps;
        }
    }

    /** 系统升级配置属性。 */
    public static class Upgrade {
        /** 是否启用升级。 */
        private boolean enabled = true;
        /** 升级工作目录（为空时取 dataDir/upgrades）。 */
        private String dir = "";
        /** 升级二进制目录。 */
        private String binDir = "/usr/local/bin";
        /** 保留备份份数。 */
        private int backupKeep = 3;
        /** 是否允许 systemctl 重启。 */
        private boolean useSystemd = true;
        /** systemd 服务名。 */
        private String service = "monitor-server.service";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getDir() {
            return dir;
        }

        public void setDir(String dir) {
            this.dir = dir;
        }

        public String getBinDir() {
            return binDir;
        }

        public void setBinDir(String binDir) {
            this.binDir = binDir;
        }

        public int getBackupKeep() {
            return backupKeep;
        }

        public void setBackupKeep(int backupKeep) {
            this.backupKeep = backupKeep;
        }

        public boolean isUseSystemd() {
            return useSystemd;
        }

        public void setUseSystemd(boolean useSystemd) {
            this.useSystemd = useSystemd;
        }

        public String getService() {
            return service;
        }

        public void setService(String service) {
            this.service = service;
        }
    }
}
