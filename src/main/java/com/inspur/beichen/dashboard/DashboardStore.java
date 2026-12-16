package com.inspur.beichen.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * 自定义仪表盘存储：持久化到配置文档 {@code dashboards}（明文 YAML），
 * 与 Go 版同命名空间、同 camelCase 结构，两版可互相读取。
 */
public class DashboardStore {

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "dashboards";

    /** 配置文持久化器。 */
    private final ConfigDocumentPersister persister;
    /** 时钟源（毫秒时间戳）。 */
    private final LongSupplier clock;
    /** 仪表盘文档 YAML 序列化器。 */
    private final YAMLMapper yaml;

    /** 内存中的看板列表。 */
    private List<Dashboard> dashboards = new ArrayList<>();

    /** 使用配置文档存储构造（默认系统时钟）。 */
    public DashboardStore(ConfigDocumentStore documents) {
        this(new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml"));
    }

    /** 使用指定持久化器构造（默认系统时钟）。 */
    public DashboardStore(ConfigDocumentPersister persister) {
        this(persister, System::currentTimeMillis);
    }

    /** 使用指定持久化器与时钟构造，并加载已有看板。 */
    public DashboardStore(ConfigDocumentPersister persister, LongSupplier clock) {
        this.persister = persister;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.yaml = YAMLMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .build();
        load();
    }

    /** 从配置文档加载看板；文档不存在视为空，读取或解析失败抛出异常避免覆盖原数据。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            throw new IllegalStateException("读取仪表盘配置失败", e);
        }
        if (data == null) {
            return;
        }
        FileModel fm;
        try {
            fm = yaml.readValue(data, FileModel.class);
        } catch (Exception e) {
            throw new IllegalStateException("解析仪表盘配置失败", e);
        }
        if (fm == null || fm.dashboards == null) {
            return;
        }
        List<Dashboard> loaded = new ArrayList<>();
        for (Dashboard d : fm.dashboards) {
            if (d == null) {
                continue;
            }
            if (d.id == null || d.id.isBlank()) {
                d.id = newId(loaded);
            }
            d.panels = normalizePanels(d.panels);
            loaded.add(d);
        }
        this.dashboards = loaded;
    }

    /** 返回全部看板副本（按名称升序）。 */
    public synchronized List<Dashboard> list() {
        List<Dashboard> out = new ArrayList<>(dashboards);
        out.sort(Comparator.comparing(d -> d.name == null ? "" : d.name));
        return out;
    }

    /** 按 ID 取看板。 */
    public synchronized Optional<Dashboard> get(String id) {
        for (Dashboard d : dashboards) {
            if (d.id != null && d.id.equals(id)) {
                return Optional.of(d);
            }
        }
        return Optional.empty();
    }

    /** 新建看板：名称不能为空，生成 ID 与更新时间并落盘。 */
    public synchronized Dashboard create(String name, List<Dashboard.Panel> panels) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("看板名称不能为空");
        }
        Dashboard d = new Dashboard();
        d.id = newId(dashboards);
        d.name = name;
        d.updated = clock.getAsLong();
        d.panels = normalizePanels(panels);
        List<Dashboard> next = new ArrayList<>(dashboards);
        next.add(d);
        persist(next);
        dashboards = next;
        return d;
    }

    /** 更新看板名称与面板；看板不存在时抛出异常。 */
    public synchronized void update(String id, String name, List<Dashboard.Panel> panels) {
        int index = indexOf(id);
        if (index < 0) {
            throw new IllegalArgumentException("看板不存在: " + id);
        }
        Dashboard updated = new Dashboard();
        updated.id = id;
        updated.name = name;
        updated.updated = clock.getAsLong();
        updated.panels = normalizePanels(panels);
        List<Dashboard> next = new ArrayList<>(dashboards);
        next.set(index, updated);
        persist(next);
        dashboards = next;
    }

    /** 删除看板；看板不存在时抛出异常。 */
    public synchronized void delete(String id) {
        int index = indexOf(id);
        if (index < 0) {
            throw new IllegalArgumentException("看板不存在: " + id);
        }
        List<Dashboard> next = new ArrayList<>(dashboards);
        next.remove(index);
        persist(next);
        dashboards = next;
    }

    /** 查找看板下标，不存在返回 -1。 */
    private int indexOf(String id) {
        for (int i = 0; i < dashboards.size(); i++) {
            Dashboard d = dashboards.get(i);
            if (d.id != null && d.id.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    /** 生成不重复的看板 ID。 */
    private static String newId(List<Dashboard> existing) {
        String id;
        do {
            id = "db-" + System.nanoTime();
            boolean duplicate = false;
            for (Dashboard d : existing) {
                if (id.equals(d.id)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                return id;
            }
        } while (true);
    }

    /** 归一化面板列表：null 转空列表，清理空可选字段与 0 步长，保证落盘与 Go 版 omitempty 一致。 */
    private static List<Dashboard.Panel> normalizePanels(List<Dashboard.Panel> panels) {
        List<Dashboard.Panel> out = new ArrayList<>();
        if (panels == null) {
            return out;
        }
        for (Dashboard.Panel p : panels) {
            if (p == null) {
                continue;
            }
            Dashboard.Panel copy = new Dashboard.Panel();
            copy.title = blankToNull(p.title);
            copy.chartType = blankToNull(p.chartType);
            copy.metric = blankToNull(p.metric);
            copy.node = blankToNull(p.node);
            copy.instance = blankToNull(p.instance);
            copy.range = blankToNull(p.range);
            copy.size = blankToNull(p.size);
            copy.step = p.step == null || p.step <= 0 ? null : p.step;
            if (p.labels != null && !p.labels.isEmpty()) {
                Map<String, String> labels = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : p.labels.entrySet()) {
                    if (e.getKey() != null) {
                        labels.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
                    }
                }
                if (!labels.isEmpty()) {
                    copy.labels = labels;
                }
            }
            out.add(copy);
        }
        return out;
    }

    /** 空串归一化为 null，便于序列化时省略可选字段。 */
    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** 写入配置文档。 */
    private void persist(List<Dashboard> list) {
        FileModel fm = new FileModel();
        fm.dashboards = list;
        try {
            persister.save(yaml.writeValueAsBytes(fm), "system");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("保存仪表盘配置失败", e);
        }
    }

    /** 磁盘文档结构：根节点 {@code dashboards}。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FileModel {
        /** 全部看板。 */
        public List<Dashboard> dashboards = new ArrayList<>();
    }
}
