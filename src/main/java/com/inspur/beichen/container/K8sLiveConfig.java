package com.inspur.beichen.container;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Server 侧 K8s 直连凭据配置（k8s-live.yaml）。每次查询时读取，改完即生效。
 * 文件缺失视为空配置；{@link #list()} 只返回脱敏字段，{@link #get(String)} 才带凭据。
 */
public class K8sLiveConfig {

    /**
     * 脱敏后的集群视图。
     *
     * @param name        集群名
     * @param apiServer   apiserver 地址
     * @param insecureTLS 是否跳过 TLS 校验
     */
    public record View(String name, String apiServer, boolean insecureTLS) {
    }

    /**
     * 集群完整配置（含凭据，仅在 Server 内部使用）。
     *
     * @param name        集群名
     * @param apiServer   apiserver 地址
     * @param token       鉴权 token
     * @param kubeconfig  kubeconfig 文件路径
     * @param insecureTLS 是否跳过 TLS 校验
     * @param caBase64    Base64 编码的 CA 证书
     */
    public record Cluster(String name, String apiServer, String token, String kubeconfig,
                          boolean insecureTLS, String caBase64) {
    }

    /** 配置文件路径。 */
    private final Path path;

    /** 创建 K8sLiveConfig 实例，接收Path。 */
    public K8sLiveConfig(Path path) {
        this.path = path;
    }

    /** 返回配置文件路径。 */
    public Path path() {
        return path;
    }

    /** 返回脱敏的集群列表。 */
    public List<View> list() {
        List<Cluster> all = load();
        List<View> out = new ArrayList<>(all.size());
        for (Cluster c : all) {
            out.add(new View(c.name(), c.apiServer(), c.insecureTLS()));
        }
        return out;
    }

    /** 按集群名获取完整配置。 */
    public Optional<Cluster> get(String name) {
        if (name == null) {
            return Optional.empty();
        }
        for (Cluster c : load()) {
            if (name.equals(c.name())) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    /** 读取并解析 YAML 配置；文件缺失或格式错误时返回空列表。 */
    @SuppressWarnings("unchecked")
    private List<Cluster> load() {
        if (!Files.exists(path)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(path)) {
            Object loaded = new Yaml().load(in);
            if (!(loaded instanceof Map<?, ?> root)) {
                return List.of();
            }
            Object rawClusters = root.get("clusters");
            if (!(rawClusters instanceof List<?> list)) {
                return List.of();
            }
            List<Cluster> out = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> cm = (Map<String, Object>) m;
                out.add(new Cluster(
                        str(cm.get("name")),
                        str(cm.get("apiServer")),
                        str(cm.get("token")),
                        str(cm.get("kubeconfig")),
                        bool(cm.get("insecureTLS")),
                        str(cm.get("caBase64"))));
            }
            return out;
        } catch (IOException | RuntimeException e) {
            // 与 Go 版一致：读取/解析失败时 List/Get 返回空，查询侧报「集群未配置」
            return List.of();
        }
    }

    /** 将 YAML 值转为字符串（null 转空串）。 */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 将 YAML 值转为布尔值（仅 true 视为真）。 */
    private static boolean bool(Object value) {
        return value instanceof Boolean b && b;
    }
}
