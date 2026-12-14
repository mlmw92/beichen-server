package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分组配置存储：配置文档 {@code alert_grouping}，与 Go 版同命名空间、同 camelCase YAML。
 */
public class GroupingStore {

    private static final Logger LOG = LoggerFactory.getLogger(GroupingStore.class);

    public static final String NAMESPACE = "alert_grouping";

    private final ConfigDocumentPersister persister;
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    private volatile GroupingConfig config = new GroupingConfig();

    public GroupingStore(ConfigDocumentStore documents) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        config.normalize();
        load();
    }

    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取分组配置失败，使用默认值", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            GroupingConfig cfg = yaml.readValue(data, GroupingConfig.class);
            if (cfg != null) {
                cfg.normalize();
                config = cfg;
            }
        } catch (Exception e) {
            LOG.warn("解析分组配置失败，使用默认值", e);
        }
    }

    public GroupingConfig get() {
        return config;
    }

    public synchronized void save(GroupingConfig incoming) {
        GroupingConfig next = incoming == null ? new GroupingConfig() : incoming;
        next.normalize();
        try {
            persister.save(yaml.writeValueAsBytes(next), "system");
            config = next;
        } catch (Exception e) {
            throw new IllegalStateException("保存分组配置失败: " + e.getMessage(), e);
        }
    }

    /** 解析 Go 风格时长；非法值由调用方决定回落策略。 */
    public static long parseDuration(String value) {
        if (value == null || value.isBlank()) {
            return -1;
        }
        long millis = 0;
        int i = 0;
        boolean any = false;
        while (i < value.length()) {
            int start = i;
            while (i < value.length() && (Character.isDigit(value.charAt(i)) || value.charAt(i) == '.')) {
                i++;
            }
            if (i == start) {
                return -1;
            }
            double amount;
            try {
                amount = Double.parseDouble(value.substring(start, i));
            } catch (NumberFormatException e) {
                return -1;
            }
            int unitStart = i;
            while (i < value.length() && Character.isLetter(value.charAt(i))) {
                i++;
            }
            String unit = value.substring(unitStart, i);
            double factor = switch (unit) {
                case "ms" -> 1;
                case "s" -> 1_000;
                case "m" -> 60_000;
                case "h" -> 3_600_000;
                default -> -1;
            };
            if (factor < 0) {
                return -1;
            }
            millis += (long) (amount * factor);
            any = true;
        }
        return any ? millis : -1;
    }
}
