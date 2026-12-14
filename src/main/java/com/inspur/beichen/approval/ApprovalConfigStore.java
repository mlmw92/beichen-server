package com.inspur.beichen.approval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 审批配置文档：保存即热生效；读取失败不静默回退成默认关闭。 */
public class ApprovalConfigStore {

    public static final String NAMESPACE = "approval_config";

    private static final Logger LOG = LoggerFactory.getLogger(ApprovalConfigStore.class);
    private static final ObjectMapper OM = new ObjectMapper();

    private final ConfigDocumentPersister persister;
    private ApprovalConfig config = ApprovalConfig.defaultConfig();
    private String loadError;

    public ApprovalConfigStore(ConfigDocumentPersister persister) {
        this.persister = persister;
        load();
    }

    public String loadError() {
        return loadError;
    }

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

    public synchronized ApprovalConfig get() {
        return config.copy();
    }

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
