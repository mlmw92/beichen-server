package com.inspur.beichen;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "beichen.data-dir=./target/test-data",
        "beichen.tsdb.addr=http://127.0.0.1:18428",
        "beichen.database.dsn=jdbc:h2:mem:beichen;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "beichen.database.max-open-conns=2",
        "beichen.database.max-idle-conns=1",
        "beichen.auth.enabled=false",
        "beichen.auth.username=admin",
        "beichen.auth.password=",
        "beichen.auth.secret=test-secret",
        "beichen.agent-auth.enabled=false",
        "beichen.agent-auth.secret=",
        "spring.sql.init.mode=always"
})
class BeichenApplicationContextTest {

    @Test
    void contextLoads() {
    }
}
