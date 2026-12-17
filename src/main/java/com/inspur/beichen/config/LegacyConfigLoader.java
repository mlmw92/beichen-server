package com.inspur.beichen.config;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** 读取 server.yaml 并转换为 LegacyConfig；缺省项回退到与英招 Go 版一致的默认值。 */
public final class LegacyConfigLoader {

    /**
     * 加载配置文件；database.dsn 与 tsdb.addr 为必填，缺失时抛出 IllegalStateException。
     */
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
                    strOr(root.get("auditKeyFile"), LegacyConfig.DEFAULT_AUDIT_KEY_FILE),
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
                            strOr(upgrade.get("service"), "monitor-server.service")),
                    strOr(root.get("geoipFile"), LegacyConfig.defaultGeoipFile(dataDir)));
        }
    }

    /** 读取 long 配置；类型不是 Number 时返回 fallback。 */
    private static long longOr(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    /** 把 YAML 节点安全转换为 Map；非 Map 或缺失时返回空 Map。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** 把 YAML 值转为字符串；null 转为空串。 */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 读取字符串配置；缺失或空白时返回 fallback。 */
    private static String strOr(Object value, String fallback) {
        String s = str(value);
        return s.isBlank() ? fallback : s;
    }

    /** 读取 int 配置；类型不是 Number 时返回 fallback。 */
    private static int intOr(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    /** 读取布尔配置；仅显式 true 时为 true，其余为 false。 */
    private static boolean bool(Object value) {
        return value instanceof Boolean b && b;
    }

    /** 读取布尔配置；未配置或类型不是 Boolean 时返回 fallback（用于默认启用的开关）。 */
    private static boolean boolOr(Object value, boolean fallback) {
        return value instanceof Boolean b ? b : fallback;
    }
}
