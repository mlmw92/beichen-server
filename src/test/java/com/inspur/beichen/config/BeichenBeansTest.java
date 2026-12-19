package com.inspur.beichen.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BeichenBeansTest {

    @Test
    void generatesSecretsWhenEnabledAndBlank() {
        BeichenProperties props = new BeichenProperties();
        props.getTsdb().setAddr("http://127.0.0.1:8428");
        props.getDatabase().setDsn("jdbc:h2:mem:beichen");
        props.getAuth().setEnabled(true);
        props.getAuth().setUsername("admin");
        props.getAuth().setPassword("admin");
        props.getAuth().setSecret("");
        props.getAgentAuth().setEnabled(true);
        props.getAgentAuth().setSecret("");

        ServerConfig cfg = new BeichenBeans().serverConfig(props);

        assertEquals(64, cfg.auth().secret().length());
        assertEquals(64, cfg.agentAuth().secret().length());
    }
}
