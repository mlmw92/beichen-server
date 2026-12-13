package com.inspur.beichen.auth;

import com.inspur.beichen.config.LegacyConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = AuthController.class)
@Import({AuthFilter.class, AuthControllerTest.TestBeans.class})
class AuthControllerTest {

    @TestConfiguration
    static class TestBeans {
        @Bean
        LegacyConfig legacyConfig() {
            return new LegacyConfig(":0",
                    new LegacyConfig.Tsdb("victoriametrics", "http://127.0.0.1:8428", "http://127.0.0.1:8428",
                            "/api/v1/write", "/api/v1/query", "/api/v1/query_range", 10, 30),
                    new LegacyConfig.Database("mysql", "jdbc:h2:mem:auth", 4, 2, 60, ""),
                    new LegacyConfig.Auth(true, "admin", Sm3Password.hash("secret"), "test-secret"),
                    new LegacyConfig.AgentAuth(false, ""));
        }

        @Bean
        TokenService tokenService(LegacyConfig cfg) {
            return new TokenService(cfg.auth().secret());
        }

        @Bean
        AuthService authService(LegacyConfig cfg, TokenService tokens) {
            return new AuthService(cfg.auth(), tokens);
        }
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void loginReturnsTokenAndCookie() throws Exception {
        mvc.perform(post("/api/v1/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"secret\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authEnabled").value(true))
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.token").isString())
                .andExpect(cookie().exists("yingzhao_token"));
    }

    @Test
    void wrongPasswordIsUnauthorized() throws Exception {
        mvc.perform(post("/api/v1/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"bad\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("用户名或密码错误"));
    }

    @Test
    void meRequiresTokenAndReturnsPermissions() throws Exception {
        mvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized());

        String token = loginToken();
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.permissions[0]").value("*"));
    }

    private String loginToken() throws Exception {
        String body = mvc.perform(post("/api/v1/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"secret\"}"))
                .andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(body).path("token").asText();
    }
}
