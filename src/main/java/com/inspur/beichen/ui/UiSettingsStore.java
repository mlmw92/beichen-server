package com.inspur.beichen.ui;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 系统 UI 品牌与模块开关存储：持久化到配置文档 {@code ui}（明文 YAML），
 * 与 Go 版同命名空间、同字段结构，两版可互相读取。
 *
 * <p>旧版北辰把界面设置加密存放在 {@code ui_settings}（JSON）：新文档不存在时
 * 会自动读取旧文档并迁移为新的明文 YAML，避免升级后品牌与模块开关丢失。</p>
 */
public class UiSettingsStore {

    /** 配置文档命名空间（与 Go 版一致）。 */
    public static final String NAMESPACE = "ui";
    /** 旧版北辰界面设置命名空间（JSON + 主密钥加密）。 */
    public static final String LEGACY_NAMESPACE = "ui_settings";
    /** 默认系统名称。 */
    public static final String DEFAULT_NAME = "北辰";
    /** 默认侧栏副标题。 */
    public static final String DEFAULT_SUBTITLE = "运维平台";
    /** 系统名称最大字符数（按码点计）。 */
    public static final int MAX_NAME_LEN = 64;
    /** Logo（data URL 明文）最大字节数，约对应 3MB 原图。 */
    public static final int MAX_LOGO_LEN = 4 * 1024 * 1024;
    /** 页脚文本最大字符数（按码点计）。 */
    public static final int MAX_FOOTER_LEN = 512;
    /** 侧栏副标题最大字符数（按码点计）。 */
    public static final int MAX_SUBTITLE_LEN = 32;
    /** 不可关闭的模块与页面：发现与处置主线两端、告警整域与唯一能改回配置的系统域。 */
    public static final Set<String> LOCKED_MODULE_KEYS = Set.of("overview", "alerts", "alerting", "system");

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(UiSettingsStore.class);

    /** 配置文档持久化器（明文 YAML）。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml;
    /** 当前内存中的配置。 */
    private UiConfig cfg = defaultConfig();

    /** 使用配置文档存储构造并加载已有配置（不迁移旧版 ui_settings）。 */
    public UiSettingsStore(ConfigDocumentStore documents) {
        this(documents, null);
    }

    /**
     * 使用配置文档存储构造并加载已有配置；新文档不存在且提供旧版主密钥时，
     * 自动尝试从旧版 {@code ui_settings} 迁移。
     */
    public UiSettingsStore(ConfigDocumentStore documents, byte[] legacyMasterKey) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        this.yaml = YAMLMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .build();
        boolean exists = load();
        if (!exists && legacyMasterKey != null) {
            migrateLegacy(documents, legacyMasterKey);
        }
    }

    /** 返回默认品牌配置（北辰）。 */
    public static UiConfig defaultConfig() {
        return new UiConfig();
    }

    /**
     * 从配置文档加载；文档不存在或解析失败时使用默认值，避免启动被损坏配置拖垮。
     *
     * @return 文档是否存在（存在但解析失败也返回 true，避免误触发旧配置迁移覆盖）
     */
    private boolean load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取 UI 配置失败，使用默认值", e);
            return true;
        }
        if (data == null) {
            return false;
        }
        UiConfig loaded;
        try {
            loaded = yaml.readValue(data, UiConfig.class);
        } catch (Exception e) {
            LOG.warn("解析 UI 配置失败，使用默认值", e);
            return true;
        }
        if (loaded == null) {
            return true;
        }
        normalizeLoaded(loaded);
        cfg = loaded;
        return true;
    }

    /** 把加载后的配置字段归一化：空值回退默认，disabled 为 null 时置空表。 */
    private static void normalizeLoaded(UiConfig loaded) {
        if (loaded.name == null || loaded.name.trim().isEmpty()) {
            loaded.name = DEFAULT_NAME;
        }
        if (loaded.logo == null) {
            loaded.logo = "";
        }
        if (loaded.footer == null) {
            loaded.footer = "";
        }
        if (loaded.subtitle == null) {
            loaded.subtitle = DEFAULT_SUBTITLE;
        }
        if (loaded.disabled == null) {
            loaded.disabled = new ArrayList<>();
        }
    }

    /** 读取旧版加密 JSON 配置并迁移保存到新的明文 YAML 命名空间；失败时保留默认值。 */
    private void migrateLegacy(ConfigDocumentStore documents, byte[] legacyMasterKey) {
        try {
            ConfigDocumentPersister legacy = new ConfigDocumentPersister(
                    documents, LEGACY_NAMESPACE, legacyMasterKey, "json");
            byte[] data = legacy.load();
            if (data == null) {
                return;
            }
            ObjectMapper om = new ObjectMapper()
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
            UiConfig loaded = om.readValue(data, UiConfig.class);
            if (loaded == null) {
                return;
            }
            normalizeLoaded(loaded);
            save(loaded);
            LOG.info("已将旧版 ui_settings 配置迁移到 ui 命名空间");
        } catch (Exception e) {
            LOG.warn("迁移旧版 ui_settings 配置失败，使用默认值", e);
        }
    }

    /** 返回当前配置副本。 */
    public synchronized UiConfig get() {
        return cfg.copy();
    }

    /** 判断某个模块/页面是否被关闭。 */
    public boolean disabled(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (this) {
            return cfg.disabled != null && cfg.disabled.contains(key);
        }
    }

    /**
     * 校验并持久化新配置：名称留空回退默认，长度/Logo 协议校验，
     * 关闭清单去空白、去重并拒绝不可关闭项；成功后才更新内存。
     */
    public synchronized UiConfig save(UiConfig input) {
        UiConfig c = input == null ? defaultConfig() : input.copy();
        String name = c.name == null ? "" : c.name.trim();
        c.name = name.isEmpty() ? DEFAULT_NAME : name;
        if (codePoints(c.name) > MAX_NAME_LEN) {
            throw new IllegalArgumentException("系统名称过长（上限 " + MAX_NAME_LEN + " 字符）");
        }
        if (c.logo == null) {
            c.logo = "";
        }
        if (c.logo.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_LOGO_LEN) {
            throw new IllegalArgumentException(
                    "Logo 数据过大（上限 " + MAX_LOGO_LEN + " 字节，建议小于 3MB）");
        }
        if (!c.logo.isEmpty() && !isValidLogo(c.logo)) {
            throw new IllegalArgumentException("Logo 仅支持图片 data URL（data:image/...;base64,）或 http(s) 链接");
        }
        if (c.footer == null) {
            c.footer = "";
        }
        if (codePoints(c.footer) > MAX_FOOTER_LEN) {
            throw new IllegalArgumentException("页脚文本过长（上限 " + MAX_FOOTER_LEN + " 字符）");
        }
        if (c.subtitle == null) {
            c.subtitle = "";
        }
        if (codePoints(c.subtitle) > MAX_SUBTITLE_LEN) {
            throw new IllegalArgumentException("侧栏副标题过长（上限 " + MAX_SUBTITLE_LEN + " 字符）");
        }
        c.disabled = normalizeDisabled(c.disabled);
        byte[] data;
        try {
            data = yaml.writeValueAsBytes(c);
        } catch (Exception e) {
            throw new IllegalStateException("保存 UI 配置失败", e);
        }
        persister.save(data, "");
        cfg = c;
        return cfg.copy();
    }

    /** 校验 Logo 为图片 data URL 或 http(s) URL。 */
    private static boolean isValidLogo(String s) {
        if (s.startsWith("data:image/") && s.contains("base64,")) {
            return true;
        }
        return s.startsWith("http://") || s.startsWith("https://");
    }

    /** 关闭清单去空白、去空、去重并拒绝锁定项，保持原有顺序。 */
    private static List<String> normalizeDisabled(List<String> list) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (list == null) {
            return out;
        }
        for (String raw : list) {
            if (raw == null) {
                continue;
            }
            String key = raw.trim();
            if (key.isEmpty() || seen.contains(key)) {
                continue;
            }
            if (LOCKED_MODULE_KEYS.contains(key)) {
                throw new IllegalArgumentException("模块 \"" + key + "\" 不允许关闭");
            }
            seen.add(key);
            out.add(key);
        }
        return out;
    }

    /** 按 Unicode 码点计数（对齐 Go 的 rune 计数）。 */
    private static int codePoints(String s) {
        return s.codePointCount(0, s.length());
    }
}
