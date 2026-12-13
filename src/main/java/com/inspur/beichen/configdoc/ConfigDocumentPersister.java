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

    public record Envelope(String format, String encoding, String nonce, String data) {
    }

    private static final ObjectMapper OM = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int GCM_TAG_BITS = 128;

    private final ConfigDocumentStore store;
    private final String namespace;
    private final byte[] key;
    private final String format;
    private long version;

    public ConfigDocumentPersister(ConfigDocumentStore store, String namespace, byte[] key, String format) {
        this.store = store;
        this.namespace = namespace;
        this.key = key;
        this.format = format == null || format.isBlank() ? "yaml" : format;
    }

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

    public String namespace() {
        return namespace;
    }

    private byte[] encrypt(byte[] plain, byte[] nonce) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        return cipher.doFinal(plain);
    }

    private byte[] decrypt(byte[] cipherText, byte[] nonce) throws Exception {
        if (key == null || key.length == 0) {
            throw new IllegalStateException("配置文档 " + namespace + " 已加密，但未配置主密钥");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        return cipher.doFinal(cipherText);
    }

    public static String asString(byte[] data) {
        return data == null ? null : new String(data, StandardCharsets.UTF_8);
    }
}
