package com.inspur.beichen.screen;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据大屏配置存储：持久化到配置文档 {@code screen}（明文 YAML），
 * 首次加载写入默认全开配置，旧配置缺失的模块键自动补齐。
 */
public class ScreenConfigStore {

    /** 配置文档命名空间（与 Go 版一致）。 */
    public static final String NAMESPACE = "screen";
    /** 刷新间隔可选档位（秒），与前端下拉选项保持一致。 */
    public static final List<Integer> REFRESH_INTERVALS = List.of(10, 20, 30, 60);
    /** 省级行政区名称，与前端地图 GeoJSON、经纬度表的键保持一致。 */
    public static final List<String> CN_PROVINCES = List.of(
            "北京", "天津", "上海", "重庆",
            "河北", "山西", "辽宁", "吉林", "黑龙江",
            "江苏", "浙江", "安徽", "福建", "江西", "山东",
            "河南", "湖北", "湖南", "广东", "海南",
            "四川", "贵州", "云南", "陕西", "甘肃", "青海",
            "内蒙古", "广西", "西藏", "宁夏", "新疆",
            "台湾", "香港", "澳门");

    /** 配置文档持久化器（明文 YAML）。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml;
    /** 当前内存中的配置。 */
    private ScreenConfig current = ScreenConfig.defaultConfig();

    /** 使用配置文档存储构造并加载已有配置。 */
    public ScreenConfigStore(ConfigDocumentStore documents) {
        this(new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml"));
    }

    /** 使用指定持久化器构造并加载已有配置。 */
    public ScreenConfigStore(ConfigDocumentPersister persister) {
        this.persister = persister;
        this.yaml = YAMLMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .build();
        loadOrInit();
    }

    /** 判断刷新间隔是否为受支持的档位。 */
    public static boolean isValidRefreshInterval(int value) {
        return REFRESH_INTERVALS.contains(value);
    }

    /** 判断服务器所在地是否为受支持的省级行政区。 */
    public static boolean isValidDeployLocation(String value) {
        return value != null && CN_PROVINCES.contains(value);
    }

    /** 加载已有配置；文档不存在则写入默认配置，旧配置缺键补齐、非法值回退默认。 */
    private void loadOrInit() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            throw new IllegalStateException("读取大屏配置失败", e);
        }
        ScreenConfig initial = ScreenConfig.defaultConfig();
        if (data == null) {
            current = initial;
            persist(initial);
            return;
        }
        ScreenConfig c;
        try {
            c = yaml.readValue(data, ScreenConfig.class);
        } catch (Exception e) {
            throw new IllegalStateException("解析大屏配置失败", e);
        }
        if (c == null) {
            c = initial;
        }
        if (c.modules == null) {
            c.modules = new LinkedHashMap<>(initial.modules);
        } else {
            // 老配置补齐新增模块 key（默认开启），避免升级后新板块不显示
            for (Map.Entry<String, Boolean> e : initial.modules.entrySet()) {
                c.modules.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        // 老配置缺省或非预设档位时回退到默认值
        if (!isValidRefreshInterval(c.refreshInterval)) {
            c.refreshInterval = initial.refreshInterval;
        }
        // 显式填写但非省级行政区时回退；留空表示自动探测，保持不变
        if (c.deployLocation == null) {
            c.deployLocation = "";
        } else if (!c.deployLocation.isEmpty() && !isValidDeployLocation(c.deployLocation)) {
            c.deployLocation = initial.deployLocation;
        }
        current = c;
    }

    /** 返回当前配置副本。 */
    public synchronized ScreenConfig get() {
        return current.copy();
    }

    /** 保存配置（modules 为 null 时存为空表，对齐 Go 版行为）。 */
    public synchronized void save(ScreenConfig input) {
        ScreenConfig c = input == null ? new ScreenConfig() : input.copy();
        if (c.modules == null) {
            c.modules = new LinkedHashMap<>();
        }
        persist(c);
        current = c;
    }

    /** 序列化为 YAML 并落盘。 */
    private void persist(ScreenConfig c) {
        try {
            byte[] data = yaml.writeValueAsBytes(c);
            persister.save(data, "");
        } catch (Exception e) {
            throw new IllegalStateException("保存大屏配置失败", e);
        }
    }
}
