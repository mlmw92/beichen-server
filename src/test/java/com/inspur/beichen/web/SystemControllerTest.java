package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import com.inspur.beichen.dial.DialStatusService;
import com.inspur.beichen.ingest.AgentAuth;
import com.inspur.beichen.node.AgentUpgradeService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 系统接口：安装信息（含代理模板与密钥保护）与 Agent 接入鉴权预检。 */
class SystemControllerTest {

    private MockMvc mvc(LegacyConfig.AgentAuth agentAuth, LegacyConfig.Auth auth) {
        AgentAuth checker = new AgentAuth(agentAuth);
        AgentUpgradeService upgrade = mock(AgentUpgradeService.class);
        org.mockito.Mockito.when(upgrade.latestVersion()).thenReturn("1.45.1");
        SystemController controller = new SystemController(agentAuth, checker,
                mock(DialStatusService.class), mock(ReadinessService.class), upgrade);
        controller.setAuthConfig(auth);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void versionReportsServerAndLatestAgentVersion() throws Exception {
        mvc(new LegacyConfig.AgentAuth(false, ""), auth(false))
                .perform(get("/api/v1/version"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.server").value("1.0.0"))
                .andExpect(jsonPath("$.version").value("1.0.0"))
                .andExpect(jsonPath("$.agent").value("1.45.1"));
    }

    private static LegacyConfig.Auth auth(boolean enabled) {
        return new LegacyConfig.Auth(enabled, "admin", "", "token-secret");
    }

    @Test
    void installInfoRejectsWhenAgentAuthEnabledButLoginDisabled() throws Exception {
        mvc(new LegacyConfig.AgentAuth(true, "agent-secret"), auth(false))
                .perform(get("/api/v1/install-info"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(
                        "Agent 接入认证已开启，请先开启 Server 登录认证后获取安装信息"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void installInfoReturnsFullCommandAndProxyTemplates() throws Exception {
        MockMvc mockMvc = mvc(new LegacyConfig.AgentAuth(false, ""), auth(true));
        String body = mockMvc.perform(get("/api/v1/install-info").header("Host", "srv.example:8080"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverURL").value("http://srv.example:8080"))
                .andExpect(jsonPath("$.authEnabled").value(false))
                .andExpect(jsonPath("$.secret").value(""))
                .andExpect(jsonPath("$.command").value(
                        "curl -fsSL http://srv.example:8080/install/agent-install.sh | bash -s -- --server http://srv.example:8080"))
                .andExpect(jsonPath("$.proxyTemplates.edge.command").value(containsString(
                        "--mode edge --listen :18080 --hub-addr <HUB_IP>:8443 --server http://<EDGE_REPORT_HOST>:8080 --base-url http://<EDGE_DOWNLOAD_HOST>:8080/bin --tls-cert /path/edge.crt --tls-key /path/edge.key --tls-ca /path/ca.crt")))
                .andExpect(jsonPath("$.proxyTemplates.edge.config").value(containsString("mode: \"edge\"")))
                .andExpect(jsonPath("$.proxyTemplates.edge.config").value(containsString("tlsCert: \"/path/edge.crt\"")))
                .andExpect(jsonPath("$.proxyTemplates.agent.command").value(containsString(
                        "http://<EDGE_IP>:18080/install/agent-install.sh | bash -s -- --server http://<EDGE_IP>:18080 --base-url http://<EDGE_IP>:18080/bin --yes")))
                .andExpect(jsonPath("$.proxyTemplates.hub.command").value(containsString(
                        "--mode hub --listen :8443 --server http://srv.example:8080 --tls-cert /path/hub.crt --tls-key /path/hub.key --tls-ca /path/ca.crt")))
                .andExpect(jsonPath("$.proxyTemplates.hub.config").value(containsString("mode: \"hub\"")))
                .andReturn().getResponse().getContentAsString();
        assertTrue(body.contains("<EDGE_DOWNLOAD_HOST>"));
    }

    @Test
    void installInfoAppendsSecretAndRespectsForwardedHeaders() throws Exception {
        MockMvc mockMvc = mvc(new LegacyConfig.AgentAuth(true, "agent-secret"), auth(true));
        mockMvc.perform(get("/api/v1/install-info")
                        .header("Host", "internal:8080")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "ops.example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverURL").value("https://ops.example.com"))
                .andExpect(jsonPath("$.authEnabled").value(true))
                .andExpect(jsonPath("$.secret").value(" --secret agent-secret"))
                .andExpect(jsonPath("$.command").value(
                        "curl -fsSL https://ops.example.com/install/agent-install.sh | bash -s -- --server https://ops.example.com --secret agent-secret"))
                .andExpect(jsonPath("$.proxyTemplates.edge.command").value(containsString("--secret agent-secret")))
                .andExpect(jsonPath("$.proxyTemplates.hub.command").value(containsString("--secret agent-secret")));
    }

    @Test
    void agentCheckReturnsAuthEnabledStateAndValidatesSecret() throws Exception {
        mvc(new LegacyConfig.AgentAuth(false, ""), auth(false))
                .perform(get("/api/v1/agent/check"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.authEnabled").value(false));

        MockMvc enabled = mvc(new LegacyConfig.AgentAuth(true, "agent-secret"), auth(true));
        enabled.perform(get("/api/v1/agent/check"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("secret mismatch"));
        enabled.perform(get("/api/v1/agent/check").header("X-Agent-Secret", "wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("secret mismatch"));
        enabled.perform(get("/api/v1/agent/check").header("X-Agent-Secret", "agent-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.authEnabled").value(true));
    }
}
