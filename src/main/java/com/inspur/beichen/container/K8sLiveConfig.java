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

    public record View(String name, String apiServer, boolean insecureTLS) {
    }

    public record Cluster(String name, String apiServer, String token, String kubeconfig,
                          boolean insecureTLS, String caBase64) {
    }

    private final Path path;

    public K8sLiveConfig(Path path) {
        this.path = path;
    }

    public Path path() {
        return path;
    }

    public List<View> list() {
        List<Cluster> all = load();
        List<View> out = new ArrayList<>(all.size());
        for (Cluster c : all) {
            out.add(new View(c.name(), c.apiServer(), c.insecureTLS()));
        }
        return out;
    }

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

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean b && b;
    }
}
