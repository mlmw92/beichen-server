package com.inspur.beichen.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TokenServiceTest {

    private final TokenService tokens = new TokenService("test-secret");

    @Test
    void generatesAndVerifiesToken() {
        String token = tokens.generate("admin", 7, 2_000_000_000L);
        TokenService.Verified v = tokens.verify(token).orElseThrow();
        assertEquals("admin", v.username());
        assertEquals(7, v.tokenVersion());
    }

    @Test
    void rejectsTamperedAndExpiredTokens() {
        String token = tokens.generate("admin", 0, 2_000_000_000L);
        assertTrue(tokens.verify(token + "x").isEmpty());
        assertTrue(tokens.verify(tokens.generate("admin", 0, 1L)).isEmpty());
    }

    @Test
    void payloadUsesUnpaddedBase64Url() {
        String token = tokens.generate("admin", 0, 2_000_000_000L);
        String payload = token.substring(0, token.indexOf('.'));
        assertFalse(payload.contains("="));
        assertFalse(payload.contains("+"));
        assertFalse(payload.contains("/"));
    }
}
