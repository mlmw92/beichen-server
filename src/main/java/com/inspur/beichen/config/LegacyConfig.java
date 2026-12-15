package com.inspur.beichen.config;

import java.nio.file.Path;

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
        Upgrade upgrade) {

    public static final String DEFAULT_DATA_DIR = "/var/lib/monitor-server";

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

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth) {
        this(listen, tsdb, database, auth, agentAuth,
                new LogVictoriaLogs("", 10, 30, 4L << 20, 1L << 20), "", "", 60,
                "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR), defaultUpgrade(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath,
                        String dataDir) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, dataDir,
                defaultReportDir(dataDir), defaultUpgrade(dataDir));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath,
                        String dataDir, String reportDir) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, dataDir, reportDir,
                defaultUpgrade(dataDir));
    }

    public record Tsdb(String backend, String addr, String queryAddr,
                       String writePath, String queryPath, String queryRangePath,
                       int writeTimeout, int queryTimeout) {
    }

    public record Database(String driver, String dsn, int maxOpenConns,
                           int maxIdleConns, int connMaxLifetimeSeconds, String masterKeyFile) {
    }

    public record Auth(boolean enabled, String username, String password, String secret) {
    }

    public record AgentAuth(boolean enabled, String secret) {
    }

    public record LogVictoriaLogs(String addr, int writeTimeout, int queryTimeout,
                                  long maxBodyBytes, long uploadRateBps) {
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
