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

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] masterKey;
    private final byte[] auditKey;

    public KeyMaterial(LegacyConfig cfg) {
        this.masterKey = loadOrCreateMaster(cfg.database().masterKeyFile());
        this.auditKey = loadOrCreateAudit(cfg.auditKeyFile());
    }

    public byte[] masterKey() {
        return masterKey;
    }

    public byte[] auditKey() {
        return auditKey;
    }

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

    private static byte[] tryHex(byte[] raw) {
        try {
            String s = new String(raw, StandardCharsets.UTF_8).trim();
            return HexFormat.of().parseHex(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void restrict(Path path) {
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {
            // Windows 等不支持 POSIX 权限的环境忽略；文件仍不进入版本库（.gitignore）
        }
    }
}
