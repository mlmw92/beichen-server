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
        String reportDir) {

    public static final String DEFAULT_DATA_DIR = "/var/lib/monitor-server";

    /** 报告文件默认目录：{@code <dataDir>/reports}。 */
    public static String defaultReportDir(String dataDir) {
        String base = dataDir == null || dataDir.isBlank() ? DEFAULT_DATA_DIR : dataDir;
        return Path.of(base, "reports").toString();
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth) {
        this(listen, tsdb, database, auth, agentAuth,
                new LogVictoriaLogs("", 10, 30, 4L << 20, 1L << 20), "", "", 60,
                "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, "./dist", "./deploy/agent-install.sh", DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, DEFAULT_DATA_DIR,
                defaultReportDir(DEFAULT_DATA_DIR));
    }

    public LegacyConfig(String listen, Tsdb tsdb, Database database, Auth auth, AgentAuth agentAuth,
                        LogVictoriaLogs logVictoriaLogs, String auditKeyFile, String webDir,
                        int offlineTimeout, String agentBinDir, String agentScriptPath,
                        String dataDir) {
        this(listen, tsdb, database, auth, agentAuth, logVictoriaLogs, auditKeyFile, webDir,
                offlineTimeout, agentBinDir, agentScriptPath, dataDir, defaultReportDir(dataDir));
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
}
