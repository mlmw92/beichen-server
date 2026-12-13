package com.inspur.beichen.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BeichenBeansTest {

    @TempDir
    Path tmp;

    @Test
    void generatesSecretsWhenEnabledAndBlank() throws Exception {
        Path file = tmp.resolve("server.yaml");
        Files.writeString(file, """
                listen: ":18080"
                tsdb:
                  addr: "http://127.0.0.1:8428"
                database:
                  dsn: "jdbc:h2:mem:beichen"
                auth:
                  enabled: true
                  username: admin
                  password: admin
                  secret: ""
                agentAuth:
                  enabled: true
                  secret: ""
                """);

        LegacyConfig cfg = new BeichenBeans().legacyConfig(file.toString());

        assertEquals(64, cfg.auth().secret().length());
        assertEquals(64, cfg.agentAuth().secret().length());
    }
}
