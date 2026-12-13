package com.inspur.beichen.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

public final class TokenService {

    public record Verified(String username, long tokenVersion) {
    }

    private final byte[] secret;

    public TokenService(String secret) {
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    public String generate(String username, long tokenVersion, long expSeconds) {
        String payload = username + ":" + tokenVersion + ":" + expSeconds;
        String sig = base64Url(hmac(payload));
        return base64Url(payload.getBytes(StandardCharsets.UTF_8)) + "." + sig;
    }

    public Optional<Verified> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.')) {
            return Optional.empty();
        }
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(token.substring(0, dot)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String expected = base64Url(hmac(payload));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.substring(dot + 1).getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        int first = payload.indexOf(':');
        int last = payload.lastIndexOf(':');
        if (first <= 0 || last <= first) {
            return Optional.empty();
        }
        try {
            long tv = Long.parseLong(payload.substring(first + 1, last));
            long exp = Long.parseLong(payload.substring(last + 1));
            if (System.currentTimeMillis() / 1000 > exp) {
                return Optional.empty();
            }
            return Optional.of(new Verified(payload.substring(0, first), tv));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private byte[] hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Token 签名失败", e);
        }
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
