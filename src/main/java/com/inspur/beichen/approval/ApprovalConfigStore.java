package com.inspur.beichen.approval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 审批配置文档：保存即热生效；读取失败不静默回退成默认关闭。 */
public class ApprovalConfigStore {

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "approval_config";

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalConfigStore.class);
    /** JSON 序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** 当前生效配置。 */
    private ApprovalConfig config = ApprovalConfig.defaultConfig();
    /** 加载错误信息（无错误为 null）。 */
    private String loadError;

    /** 创建 ApprovalConfigStore 实例，接收ConfigDocumentPersister。 */
    public ApprovalConfigStore(ConfigDocumentPersister persister) {
        this.persister = persister;
        load();
    }

    /** 返回加载时的错误信息。 */
    public String loadError() {
        return loadError;
    }

    /** 从配置文档加载审批配置；失败时记录错误并保持当前默认值，不覆盖已有文档。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = "读取审批配置失败: " + e.getMessage();
            LOG.error("读取审批配置失败，避免审批开关静默回到默认关闭", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            ApprovalConfig loaded = OM.readValue(data, ApprovalConfig.class);
            loaded.normalize();
            synchronized (this) {
                config = loaded;
            }
        } catch (Exception e) {
            loadError = "解析审批配置失败: " + e.getMessage();
            LOG.error("解析审批配置失败，避免审批开关静默回到默认关闭", e);
        }
    }

    /** 返回当前配置副本。 */
    public synchronized ApprovalConfig get() {
        return config.copy();
    }

    /** 归一化并保存配置，保存后立即生效；持久化失败抛出 IllegalStateException。 */
    public synchronized void set(ApprovalConfig cfg) {
        ApprovalConfig next = cfg == null ? ApprovalConfig.defaultConfig() : cfg.copy();
        next.normalize();
        config = next;
        try {
            persister.save(OM.writerWithDefaultPrettyPrinter().writeValueAsBytes(next), "");
        } catch (Exception e) {
            throw new IllegalStateException("保存审批配置失败: " + e.getMessage(), e);
        }
    }
}
