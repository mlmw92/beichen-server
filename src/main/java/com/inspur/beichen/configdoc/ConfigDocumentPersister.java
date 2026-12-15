package com.inspur.beichen.configdoc;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 配置文档信封：{format, encoding, nonce, data}。
 *
 * <p>数据一律按原始字节保存；encoding=base64 为明文，encoding=aes-gcm 为
 * AES-256-GCM 密文。格式只是标签，读取时不做 YAML/JSON 转换。</p>
 */
public class ConfigDocumentPersister {

    /**
     * 配置文档外层信封。
     *
     * @param format   原始内容格式（yaml 或 json）
     * @param encoding 编码方式（base64 明文或 aes-gcm 密文）
     * @param nonce    AES-GCM 随机 nonce 的 Base64；明文时为 null
     * @param data     内容或密文的 Base64
     */
    public record Envelope(String format, String encoding, String nonce, String data) {
    }

    /** 信封 JSON 编解码器。 */
    private static final ObjectMapper OM = new ObjectMapper();
    /** AES-GCM nonce 随机源。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** GCM 认证标签长度（位）。 */
    private static final int GCM_TAG_BITS = 128;

    /** 底层配置文档存储。 */
    private final ConfigDocumentStore store;
    /** 文档命名空间。 */
    private final String namespace;
    /** AES-256 主密钥；为 null/空时明文保存。 */
    private final byte[] key;
    /** 文档格式标签。 */
    private final String format;
    /** 最近一次加载/保存的乐观锁版本号。 */
    private long version;

    /** 指定存储、命名空间、可选加密密钥与格式（默认 yaml）。 */
    public ConfigDocumentPersister(ConfigDocumentStore store, String namespace, byte[] key, String format) {
        this.store = store;
        this.namespace = namespace;
        this.key = key;
        this.format = format == null || format.isBlank() ? "yaml" : format;
    }

    /** 读取并解码文档原始字节；文档不存在返回 null，格式/编码不受支持或解密失败抛异常。 */
    public byte[] load() {
        ConfigDocumentStore.Document doc = store.load(namespace);
        if (doc == null) {
            return null;
        }
        version = doc.version();
        try {
            Envelope env = OM.readValue(doc.payload(), Envelope.class);
            if (!"yaml".equals(env.format()) && !"json".equals(env.format())) {
                throw new IllegalStateException("配置文档 " + namespace + " 的格式不受支持: " + env.format());
            }
            byte[] data = Base64.getDecoder().decode(env.data());
            return switch (env.encoding()) {
                case "base64" -> data;
                case "aes-gcm" -> decrypt(data, Base64.getDecoder().decode(env.nonce()));
                default -> throw new IllegalStateException("配置文档 " + namespace + " 的编码不受支持: " + env.encoding());
            };
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("读取配置文档 " + namespace + " 失败", e);
        }
    }

    /**
     * 保存文档：配置主密钥时用随机 nonce 做 AES-GCM 加密，否则 Base64 明文保存。
     * 遇到版本冲突时重新读取最新版本并重试一次。
     */
    public void save(byte[] data, String updatedBy) {
        try {
            Envelope env;
            if (key != null && key.length > 0) {
                byte[] nonce = new byte[12];
                RANDOM.nextBytes(nonce);
                env = new Envelope(format, "aes-gcm",
                        Base64.getEncoder().encodeToString(nonce),
                        Base64.getEncoder().encodeToString(encrypt(data, nonce)));
            } else {
                env = new Envelope(format, "base64", null,
                        Base64.getEncoder().encodeToString(data));
            }
            String payload = OM.writeValueAsString(env);
            try {
                version = store.save(namespace, payload, version, updatedBy);
            } catch (ConfigDocumentStore.VersionConflictException e) {
                ConfigDocumentStore.Document fresh = store.load(namespace);
                if (fresh == null) {
                    throw e;
                }
                version = fresh.version();
                version = store.save(namespace, payload, version, updatedBy);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("保存配置文档 " + namespace + " 失败", e);
        }
    }

    /** 当前文档命名空间。 */
    public String namespace() {
        return namespace;
    }

    /** 使用主密钥与给定 nonce 进行 AES-GCM 加密。 */
    private byte[] encrypt(byte[] plain, byte[] nonce) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        return cipher.doFinal(plain);
    }

    /** 使用主密钥与给定 nonce 进行 AES-GCM 解密；未配置主密钥时拒绝读取密文。 */
    private byte[] decrypt(byte[] cipherText, byte[] nonce) throws Exception {
        if (key == null || key.length == 0) {
            throw new IllegalStateException("配置文档 " + namespace + " 已加密，但未配置主密钥");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        return cipher.doFinal(cipherText);
    }

    /** 把原始字节按 UTF-8 转为字符串；null 保持 null。 */
    public static String asString(byte[] data) {
        return data == null ? null : new String(data, StandardCharsets.UTF_8);
    }
}
