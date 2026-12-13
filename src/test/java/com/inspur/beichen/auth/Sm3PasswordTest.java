package com.inspur.beichen.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class Sm3PasswordTest {

    @Test
    void sm3MatchesStandardAbcVector() {
        assertEquals("66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0",
                Sm3Password.sm3Hex("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void hashesWithSaltAndVerifies() {
        String stored = Sm3Password.hash("中文密码");
        assertTrue(stored.startsWith("sm3:"));
        assertEquals(2, stored.split(":").length - 1);
        assertTrue(Sm3Password.verify(stored, "中文密码"));
        assertFalse(Sm3Password.verify(stored, "wrong"));
    }

    @Test
    void acceptsLegacyPlaintext() {
        assertTrue(Sm3Password.verify("legacy-pass", "legacy-pass"));
        assertFalse(Sm3Password.verify("legacy-pass", "other"));
    }
}
