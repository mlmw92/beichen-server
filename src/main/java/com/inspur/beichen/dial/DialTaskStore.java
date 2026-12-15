package com.inspur.beichen.dial;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 拨测任务存储：任务配置落到配置文档命名空间 {@code dialtest}（与 Go 版共用 YAML 列表），
 * 最近一次结果留在内存供 latest 接口补充异常原因。
 *
 * <p>读取/解析失败时置 {@code loadError} 并拒绝后续写入，避免用空内存覆盖库里原始文档。</p>
 */
public class DialTaskStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(DialTaskStore.class);
    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "dialtest";

    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    /** 并发保护锁。 */
    private final Object lock = new Object();
    /** 任务索引（按 ID，保持插入顺序）。 */
    private final Map<String, DialTask> tasks = new LinkedHashMap<>();
    /** 最近一次探测结果（按任务 ID）。 */
    private final Map<String, DialResult> lastResults = new LinkedHashMap<>();
    /** 加载错误。 */
    private Exception loadError;

    /** 创建 DialTaskStore 实例，接收ConfigDocumentStore。 */
    public DialTaskStore(ConfigDocumentStore documents) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        load();
    }

    /** 返回加载错误。 */
    public Exception loadError() {
        return loadError;
    }

    /** 从配置文档加载任务列表，失败时记录错误并禁止写入。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            loadError = e;
            LOG.error("读取拨测任务失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            List<DialTask> list = yaml.readValue(data, new TypeReference<List<DialTask>>() {
            });
            if (list == null) {
                return;
            }
            for (DialTask t : list) {
                String id = t.id().isEmpty() ? newId() : t.id();
                tasks.put(id, t.withId(id).normalized());
            }
        } catch (Exception e) {
            loadError = e;
            LOG.error("解析拨测任务失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /** 返回全部任务快照。 */
    public List<DialTask> list() {
        synchronized (lock) {
            return new ArrayList<>(tasks.values());
        }
    }

    /** 按 ID 获取任务。 */
    public DialTask get(String id) {
        synchronized (lock) {
            return tasks.get(id);
        }
    }

    /** 创建任务：缺 ID 时生成，归一化后持久化。 */
    public DialTask create(DialTask task) {
        synchronized (lock) {
            DialTask t = task;
            if (t.id().isEmpty()) {
                t = t.withId(newId());
            }
            t = t.normalized();
            tasks.put(t.id(), t);
            persistLocked();
            return t;
        }
    }

    /** 更新任务（不存在返回 false）。 */
    public boolean update(DialTask task) {
        synchronized (lock) {
            if (!tasks.containsKey(task.id())) {
                return false;
            }
            tasks.put(task.id(), task.normalized());
            persistLocked();
            return true;
        }
    }

    /** 删除任务（不存在返回 false）。 */
    public boolean delete(String id) {
        synchronized (lock) {
            if (tasks.remove(id) == null) {
                return false;
            }
            persistLocked();
            return true;
        }
    }

    /** 持有锁时将任务列表写回配置文档（加载失败状态下跳过）。 */
    private void persistLocked() {
        if (loadError != null) {
            LOG.error("拨测任务存储处于读取失败状态，已跳过写入: {}", loadError.getMessage());
            return;
        }
        try {
            byte[] data = yaml.writeValueAsBytes(new ArrayList<>(tasks.values()));
            persister.save(data, "");
        } catch (Exception e) {
            LOG.warn("保存拨测任务失败", e);
        }
    }

    /** 记录任务最近一次探测结果。 */
    public void recordResult(DialResult result) {
        synchronized (lock) {
            lastResults.put(result.taskId(), result);
        }
    }

    /** 返回最近结果映射副本。 */
    public Map<String, DialResult> lastResults() {
        synchronized (lock) {
            return new LinkedHashMap<>(lastResults);
        }
    }

    /** 生成不与现有任务冲突的 ID。 */
    private String newId() {
        String id;
        do {
            id = "dt-" + Long.toString(System.nanoTime(), 36);
        } while (tasks.containsKey(id));
        return id;
    }
}
