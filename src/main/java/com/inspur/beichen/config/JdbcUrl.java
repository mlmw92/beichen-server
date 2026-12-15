package com.inspur.beichen.config;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 把英招 Go 风格 MySQL DSN（user:pass@tcp(host:port)/db?params）转换为 JDBC URL。 */
public final class JdbcUrl {

    /** 工具类不允许实例化。 */
    private JdbcUrl() {
    }

    /**
     * 转换 DSN；已是 jdbc: 开头时原样返回。仅支持 MySQL，
     * 用户与密码会从 DSN 中解析后重新以 URL 编码形式拼入查询参数。
     */
    public static String fromGoDsn(String driver, String dsn) {
        if (dsn == null || dsn.isBlank()) {
            throw new IllegalStateException("database.dsn 不能为空");
        }
        if (dsn.startsWith("jdbc:")) {
            return dsn;
        }
        String normalized = driver == null ? "mysql" : driver.toLowerCase();
        if (!normalized.equals("mysql")) {
            throw new IllegalStateException("首轮仅支持 MySQL DSN，当前 driver=" + driver);
        }
        int slash = dsn.indexOf('/');
        if (slash < 0) {
            throw new IllegalStateException("无法解析 MySQL DSN（缺少 /dbname）");
        }
        String left = dsn.substring(0, slash);
        String right = dsn.substring(slash + 1);
        int queryAt = right.indexOf('?');
        String database = queryAt >= 0 ? right.substring(0, queryAt) : right;
        String query = queryAt >= 0 ? right.substring(queryAt + 1) : "";

        String user = "";
        String password = "";
        String address = "127.0.0.1:3306";
        int at = left.lastIndexOf('@');
        if (at >= 0) {
            String credentials = left.substring(0, at);
            int colon = credentials.indexOf(':');
            if (colon >= 0) {
                user = decode(credentials.substring(0, colon));
                password = decode(credentials.substring(colon + 1));
            } else {
                user = decode(credentials);
            }
            String rest = left.substring(at + 1);
            int lparen = rest.indexOf('(');
            int rparen = rest.lastIndexOf(')');
            if (lparen >= 0 && rparen > lparen) {
                address = rest.substring(lparen + 1, rparen);
            }
        } else {
            user = left;
        }

        Map<String, String> params = new LinkedHashMap<>();
        if (!query.isBlank()) {
            for (String pair : query.split("&")) {
                if (pair.isBlank()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String key = eq > 0 ? pair.substring(0, eq) : pair;
                if ("user".equals(key) || "password".equals(key)) {
                    continue;
                }
                params.put(key, eq > 0 ? pair.substring(eq + 1) : "");
            }
        }
        StringBuilder queryString = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (queryString.length() > 0) {
                queryString.append('&');
            }
            queryString.append(e.getKey()).append('=').append(e.getValue());
        }
        if (queryString.length() > 0) {
            queryString.append('&');
        }
        queryString.append("user=").append(encode(user)).append("&password=").append(encode(password));
        return "jdbc:mysql://" + address + "/" + database + "?" + queryString;
    }

    /** URL 编码查询参数，并把空格编码为 %20 而非 +。 */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** URL 解码；遇到非法转义时原样返回，避免配置中的特殊字符导致启动失败。 */
    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }
}
