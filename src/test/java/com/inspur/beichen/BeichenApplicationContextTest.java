package com.inspur.beichen;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "beichen.config-file=src/test/resources/fixtures/server-test.yaml",
        "spring.sql.init.mode=always"
})
class BeichenApplicationContextTest {

    @Test
    void contextLoads() {
    }
}
