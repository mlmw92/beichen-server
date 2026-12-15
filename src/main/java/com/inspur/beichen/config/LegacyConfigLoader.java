package com.inspur.beichen.config;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class LegacyConfigLoader {

    public LegacyConfig load(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            Map<String, Object> root = new Yaml().load(in);
            if (root == null) {
                throw new IllegalStateException("配置文件为空: " + path);
            }
            Map<String, Object> tsdb = map(root.get("tsdb"));
            Map<String, Object> database = map(root.get("database"));
            Map<String, Object> auth = map(root.get("auth"));
            Map<String, Object> agentAuth = map(root.get("agentAuth"));
            Map<String, Object> logs = map(root.get("logVictoriaLogs"));
            Map<String, Object> upgrade = map(root.get("upgrade"));

            String dsn = str(database.get("dsn"));
            if (dsn.isBlank()) {
                throw new IllegalStateException("database.dsn 不能为空");
            }
            String tsdbAddr = str(tsdb.get("addr"));
            if (tsdbAddr.isBlank()) {
                throw new IllegalStateException("tsdb.addr 不能为空");
            }
            String dataDir = strOr(root.get("dataDir"), LegacyConfig.DEFAULT_DATA_DIR);
            return new LegacyConfig(
                    str(root.getOrDefault("listen", ":8080")),
                    new LegacyConfig.Tsdb(
                            strOr(tsdb.get("backend"), "victoriametrics"),
                            tsdbAddr,
                            strOr(tsdb.get("queryAddr"), tsdbAddr),
                            strOr(tsdb.get("writePath"), "/api/v1/write"),
                            strOr(tsdb.get("queryPath"), "/api/v1/query"),
                            strOr(tsdb.get("queryRangePath"), "/api/v1/query_range"),
                            intOr(tsdb.get("writeTimeout"), 10),
                            intOr(tsdb.get("queryTimeout"), 30)),
                    new LegacyConfig.Database(
                            strOr(database.get("driver"), "mysql"),
                            dsn,
                            intOr(database.get("maxOpenConns"), 20),
                            intOr(database.get("maxIdleConns"), 10),
                            intOr(database.get("connMaxLifetimeSeconds"), 1800),
                            str(database.get("masterKeyFile"))),
                    new LegacyConfig.Auth(
                            bool(auth.get("enabled")),
                            str(auth.get("username")),
                            str(auth.get("password")),
                            str(auth.get("secret"))),
                    new LegacyConfig.AgentAuth(
                            bool(agentAuth.get("enabled")),
                            str(agentAuth.get("secret"))),
                    new LegacyConfig.LogVictoriaLogs(
                            str(logs.get("addr")),
                            intOr(logs.get("writeTimeout"), 10),
                            intOr(logs.get("queryTimeout"), 30),
                            longOr(logs.get("maxBodyBytes"), 4L << 20),
                            longOr(logs.get("uploadRateBps"), 1L << 20)),
                    str(root.get("auditKeyFile")),
                    str(root.get("webDir")),
                    intOr(root.get("offlineTimeout"), 60),
                    strOr(root.get("agentBinDir"), "./dist"),
                    strOr(root.get("agentScriptPath"), "./deploy/agent-install.sh"),
                    dataDir,
                    strOr(root.get("reportDir"), LegacyConfig.defaultReportDir(dataDir)),
                    new LegacyConfig.Upgrade(
                            boolOr(upgrade.get("enabled"), true),
                            strOr(upgrade.get("dir"), LegacyConfig.defaultUpgradeDir(dataDir)),
                            strOr(upgrade.get("binDir"), "/usr/local/bin"),
                            intOr(upgrade.get("backupKeep"), 3),
                            boolOr(upgrade.get("useSystemd"), true),
                            strOr(upgrade.get("service"), "monitor-server.service")));
        }
    }

    private static long longOr(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String strOr(Object value, String fallback) {
        String s = str(value);
        return s.isBlank() ? fallback : s;
    }

    private static int intOr(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean b && b;
    }

    /** 读取布尔配置；未配置或类型不是 Boolean 时返回 fallback（用于默认启用的开关）。 */
    private static boolean boolOr(Object value, boolean fallback) {
        return value instanceof Boolean b ? b : fallback;
    }
}
