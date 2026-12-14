package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 维护窗口配置存储，持久化到配置文档 {@code maintenance}，与 Go 版同命名空间、同明文 YAML。
 */
public class MaintenanceStore {

    private static final Logger LOG = LoggerFactory.getLogger(MaintenanceStore.class);

    public static final String NAMESPACE = "maintenance";

    private final ConfigDocumentPersister persister;
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    private MaintenanceWindow current = new MaintenanceWindow(false, 0, 0, "");

    public MaintenanceStore(ConfigDocumentStore documents) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        load();
    }

    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取维护窗口配置失败，按未启用处理", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            MaintenanceWindow w = yaml.readValue(data, MaintenanceWindow.class);
            if (w != null) {
                current = w;
            }
        } catch (Exception e) {
            LOG.warn("解析维护窗口配置失败，按未启用处理", e);
        }
    }

    public synchronized MaintenanceWindow get() {
        return current;
    }

    public synchronized void set(MaintenanceWindow window) {
        try {
            persister.save(yaml.writeValueAsBytes(window), "system");
            current = window;
        } catch (Exception e) {
            throw new IllegalStateException("保存维护窗口失败: " + e.getMessage(), e);
        }
    }

    /** 当前时间是否处于已启用的维护窗口内。 */
    public synchronized boolean isActive(long now) {
        return current.enabled() && now >= current.start() && now <= current.end();
    }
}
