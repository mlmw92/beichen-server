package com.inspur.beichen.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JdbcUrlTest {

    @Test
    void convertsGoMySqlDsn() {
        String jdbc = JdbcUrl.fromGoDsn("mysql",
                "user:p%40ss@tcp(127.0.0.1:3306)/yingzhao?parseTime=true&loc=Local");
        assertTrue(jdbc.startsWith("jdbc:mysql://127.0.0.1:3306/yingzhao?"));
        assertTrue(jdbc.contains("user=user"));
        assertTrue(jdbc.contains("password=p%40ss"));
        assertTrue(jdbc.contains("parseTime=true"));
    }

    @Test
    void passesThroughJdbcUrl() {
        assertEquals("jdbc:h2:mem:test", JdbcUrl.fromGoDsn("mysql", "jdbc:h2:mem:test"));
    }

    @Test
    void preservesPercentEncodedQueryParams() {
        String jdbc = JdbcUrl.fromGoDsn("mysql",
                "user:p%40ss@tcp(127.0.0.1:3306)/yingzhao?loc=Asia%2FShanghai&parseTime=true");
        assertTrue(jdbc.contains("loc=Asia%2FShanghai"));
        assertFalse(jdbc.contains("loc=Asia%252FShanghai"));
        assertTrue(jdbc.contains("parseTime=true"));
    }
}
