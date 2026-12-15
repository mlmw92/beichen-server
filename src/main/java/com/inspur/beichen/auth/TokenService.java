package com.inspur.beichen.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

/** 无状态登录令牌：格式为 Base64URL(payload) + "." + Base64URL(HMAC-SHA256(payload))，payload 为 username:tokenVersion:exp。 */
public final class TokenService {

    /**
     * 校验通过后的令牌内容。
     *
     * @param username     用户名
     * @param tokenVersion 签发时的令牌版本
     */
    public record Verified(String username, long tokenVersion) {
    }

    /** HMAC 签名密钥。 */
    private final byte[] secret;

    /** 指定签名密钥；null 视为空密钥。 */
    public TokenService(String secret) {
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    /** 签发令牌，expSeconds 为 Unix 秒级过期时间。 */
    public String generate(String username, long tokenVersion, long expSeconds) {
        String payload = username + ":" + tokenVersion + ":" + expSeconds;
        String sig = base64Url(hmac(payload));
        return base64Url(payload.getBytes(StandardCharsets.UTF_8)) + "." + sig;
    }

    /** 校验签名、格式与过期时间；任意一项不通过返回空。 */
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

    /** 对 payload 计算 HMAC 签名。 */
    private byte[] hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Token 签名失败", e);
        }
    }

    /** 无填充 Base64URL 编码。 */
    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
