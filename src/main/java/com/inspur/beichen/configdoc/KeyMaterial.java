package com.inspur.beichen.configdoc;

import com.inspur.beichen.config.LegacyConfig;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;

/**
 * 主密钥与审计链密钥。密钥不进数据库、不随配置扩散；文件不存在时自动生成。
 */
@Component
public class KeyMaterial {

    /** 密钥随机源。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 配置文档加密主密钥（32 字节）；未配置密钥文件时为 null。 */
    private final byte[] masterKey;
    /** 审计链 HMAC 密钥；未配置密钥文件时为 null。 */
    private final byte[] auditKey;

    /** 按配置加载或首次生成主密钥与审计链密钥。 */
    public KeyMaterial(LegacyConfig cfg) {
        this.masterKey = loadOrCreateMaster(cfg.database().masterKeyFile());
        this.auditKey = loadOrCreateAudit(cfg.auditKeyFile());
    }

    /** 返回配置文档主密钥，可能为 null。 */
    public byte[] masterKey() {
        return masterKey;
    }

    /** 返回审计链密钥，可能为 null。 */
    public byte[] auditKey() {
        return auditKey;
    }

    /** 返回审计链密钥的 SHA-256 摘要前 8 位十六进制指纹，用于审计校验比对密钥是否变更。 */
    public String auditFingerprint() {
        if (auditKey == null) {
            return "";
        }
        try {
            byte[] sum = java.security.MessageDigest.getInstance("SHA-256").digest(auditKey);
            return HexFormat.of().formatHex(sum).substring(0, 8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 读取 32 字节原始或十六进制主密钥；文件不存在时生成新密钥并以 0600 权限写入。 */
    private static byte[] loadOrCreateMaster(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            Path p = Path.of(path);
            if (Files.exists(p)) {
                byte[] raw = Files.readAllBytes(p);
                if (raw.length == 32) {
                    return raw;
                }
                // 也接受十六进制文本形态
                byte[] hex = tryHex(raw);
                if (hex != null && hex.length == 32) {
                    return hex;
                }
                throw new IllegalStateException("主密钥长度应为 32 字节，实际 " + raw.length);
            }
            byte[] key = new byte[32];
            RANDOM.nextBytes(key);
            Path parent = p.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(p, key);
            restrict(p);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("读取/生成主密钥失败: " + path, e);
        }
    }

    /** 读取审计链密钥（十六进制或原始字节，至少 16 字节）；不存在时生成 32 字节并写为十六进制文本。 */
    private static byte[] loadOrCreateAudit(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            Path p = Path.of(path);
            if (Files.exists(p)) {
                byte[] raw = Files.readAllBytes(p);
                byte[] hex = tryHex(raw);
                if (hex != null && hex.length >= 16) {
                    return hex;
                }
                if (raw.length >= 16) {
                    return raw;
                }
                throw new IllegalStateException("审计链密钥内容过短: " + path);
            }
            byte[] key = new byte[32];
            RANDOM.nextBytes(key);
            Path parent = p.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(p, HexFormat.of().formatHex(key) + "\n", StandardCharsets.UTF_8);
            restrict(p);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("读取/生成审计链密钥失败: " + path, e);
        }
    }

    /** 尝试把文件内容按十六进制文本解析；非合法十六进制返回 null。 */
    private static byte[] tryHex(byte[] raw) {
        try {
            String s = new String(raw, StandardCharsets.UTF_8).trim();
            return HexFormat.of().parseHex(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 尽量把密钥文件权限收紧为仅属主可读写；不支持 POSIX 权限的环境忽略失败。 */
    private static void restrict(Path path) {
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {
            // Windows 等不支持 POSIX 权限的环境忽略；文件仍不进入版本库（.gitignore）
        }
    }
}
