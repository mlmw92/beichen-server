package com.inspur.beichen.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** K8s 直连配置：kubeconfig 解析与 k8s-live.yaml 凭据脱敏。 */
class K8sLiveConfigTest {

    @Test
    void parseKubeconfigUsesCurrentContext() {
        String yaml = """
                apiVersion: v1
                clusters:
                - name: c-a
                  cluster:
                    server: https://a:6443
                    certificate-authority-data: Q0FBLUE=
                - name: c-b
                  cluster:
                    server: https://b:6443
                users:
                - name: u-a
                  user:
                    token: tk-a
                - name: u-b
                  user:
                    token: tk-b
                    client-certificate-data: Q0VSVA==
                    client-key-data: S0VZ
                contexts:
                - name: ctx-a
                  context:
                    cluster: c-a
                    user: u-a
                - name: ctx-b
                  context:
                    cluster: c-b
                    user: u-b
                current-context: ctx-b
                """;
        K8sHttpClient.KubeconfigData kc = K8sHttpClient.parseKubeconfig(
                yaml.getBytes(StandardCharsets.UTF_8));
        assertEquals("https://b:6443", kc.server());
        assertEquals("tk-b", kc.token());
        assertEquals(0, kc.caData().length);
        assertEquals("CERT", new String(kc.certData(), StandardCharsets.UTF_8));
        assertEquals("KEY", new String(kc.keyData(), StandardCharsets.UTF_8));
    }

    @Test
    void listMasksCredentialsAndGetReturnsFullCluster(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("k8s-live.yaml");
        Files.writeString(file, """
                clusters:
                - name: k1
                  apiServer: https://x:6443
                  token: tk-secret
                  kubeconfig: "secret-kubeconfig"
                  caBase64: "Q0E="
                  insecureTLS: true
                """);
        K8sLiveConfig cfg = new K8sLiveConfig(file);

        var list = cfg.list();
        assertEquals(1, list.size());
        assertEquals("k1", list.get(0).name());
        assertEquals("https://x:6443", list.get(0).apiServer());
        assertTrue(list.get(0).insecureTLS());
        assertTrue(cfg.path().toString().contains("k8s-live.yaml"));

        K8sLiveConfig.Cluster c = cfg.get("k1").orElseThrow();
        assertEquals("tk-secret", c.token());
        assertEquals("secret-kubeconfig", c.kubeconfig());
        assertEquals("Q0E=", c.caBase64());
        assertTrue(cfg.get("no-such").isEmpty());
    }

    @Test
    void missingFileIsEmptyConfig(@TempDir Path tmp) {
        K8sLiveConfig cfg = new K8sLiveConfig(tmp.resolve("missing.yaml"));
        assertTrue(cfg.list().isEmpty());
        assertTrue(cfg.get("any").isEmpty());
    }
}
