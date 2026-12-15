package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.configdoc.KeyMaterial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通知渠道配置存储，持久化到配置文档 {@code notify}，与 Go 版同命名空间、
 * 同 AES-GCM 信封；敏感字段（邮件密码、钉钉/飞书加签密钥）随文档整体加密。
 */
public class NotifyStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(NotifyStore.class);

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "notify";

    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    /** 当前通知配置。 */
    private NotifyConfig current = new NotifyConfig();
    /** 加载错误（非空时禁止写入）。 */
    private RuntimeException loadError;

    /** 创建 NotifyStore 实例，接收ConfigDocumentStore、KeyMaterial。 */
    public NotifyStore(ConfigDocumentStore documents, KeyMaterial keys) {
        this(documents, keys.masterKey());
    }

    NotifyStore(ConfigDocumentStore documents, byte[] masterKey) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, masterKey, "yaml");
        load();
    }

    /** 加载并解析通知配置；失败时记录错误并禁止写入。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = e;
            LOG.error("读取通知配置失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            current = new NotifyConfig();
            current.normalize();
            return;
        }
        try {
            NotifyConfig cfg = yaml.readValue(data, NotifyConfig.class);
            current = cfg == null ? new NotifyConfig() : cfg;
            current.normalize();
        } catch (Exception e) {
            loadError = new IllegalStateException("解析通知配置文档失败", e);
            LOG.error("解析通知配置文档失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /** 返回当前配置的深拷贝（含敏感字段，仅供服务端内部使用）。 */
    public synchronized NotifyConfig get() {
        return current.copy();
    }

    /** 保存并立即生效；敏感字段留空时沿用旧值，避免前端「不修改请留空」误清空。 */
    public synchronized void save(NotifyConfig incoming, String actor) {
        if (loadError != null) {
            throw new IllegalStateException("通知配置读取失败，已禁止写入以免覆盖原数据", loadError);
        }
        if (incoming == null) {
            throw new IllegalArgumentException("通知配置不能为空");
        }
        incoming.normalize();
        NotifyConfig merged = incoming.copy();
        if (isBlank(merged.email.password)) {
            merged.email.password = current.email.password;
        }
        if (isBlank(merged.dingtalk.secret)) {
            merged.dingtalk.secret = current.dingtalk.secret;
        }
        if (isBlank(merged.feishu.secret)) {
            merged.feishu.secret = current.feishu.secret;
        }
        try {
            persister.save(yaml.writeValueAsBytes(merged), actor == null ? "" : actor);
        } catch (Exception e) {
            throw new IllegalStateException("保存通知配置失败: " + e.getMessage(), e);
        }
        current = merged;
    }

    /** 判断字符串是否为 null 或空白。 */
    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
