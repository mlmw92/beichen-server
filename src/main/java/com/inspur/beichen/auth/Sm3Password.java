package com.inspur.beichen.auth;

import org.bouncycastle.crypto.digests.SM3Digest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/** 密码哈希工具：使用国密 SM3 加随机盐存储，并兼容英招的明文/加盐格式校验。 */
public final class Sm3Password {

    /** 盐值随机源。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 十六进制编解码器。 */
    private static final HexFormat HEX = HexFormat.of();

    /** 工具类不允许实例化。 */
    private Sm3Password() {
    }

    /** 生成 "sm3:<saltHex>:<digestHex>" 格式的加盐密码哈希。 */
    public static String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return "sm3:" + HEX.formatHex(salt) + ":" + HEX.formatHex(sm3(concat(salt, utf8(password))));
    }

    /** 校验密码：非 sm3: 前缀按明文常量时间比较，sm3: 格式按盐重新计算并常量时间比较。 */
    public static boolean verify(String stored, String password) {
        if (stored == null || stored.isBlank()) {
            return false;
        }
        if (!stored.startsWith("sm3:")) {
            return MessageDigest.isEqual(utf8(stored), utf8(password));
        }
        String[] parts = stored.split(":", 3);
        if (parts.length != 3) {
            return false;
        }
        try {
            byte[] salt = HEX.parseHex(parts[1]);
            byte[] expected = HEX.parseHex(parts[2]);
            byte[] actual = sm3(concat(salt, utf8(password)));
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** 计算 SM3 摘要原始字节。 */
    public static byte[] sm3(byte[] input) {
        SM3Digest digest = new SM3Digest();
        digest.update(input, 0, input.length);
        byte[] out = new byte[digest.getDigestSize()];
        digest.doFinal(out, 0);
        return out;
    }

    /** 计算 SM3 摘要并返回十六进制字符串。 */
    public static String sm3Hex(byte[] input) {
        return HEX.formatHex(sm3(input));
    }

    /** 字符串转 UTF-8 字节；null 转为空数组。 */
    private static byte[] utf8(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    /** 拼接两个字节数组。 */
    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
