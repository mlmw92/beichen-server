package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 抑制规则存储：配置文档 {@code alert_inhibit}，与 Go 版同命名空间、同 camelCase YAML。
 * 保存后内存规则立即生效，无需重启。
 */
public class InhibitStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(InhibitStore.class);

    /** 配置文档命名空间。 */
    public static final String NAMESPACE = "alert_inhibit";

    /** 配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    /** 当前规则列表。 */
    private volatile List<InhibitRule> rules = List.of();

    /** 创建 InhibitStore 实例，接收ConfigDocumentStore。 */
    public InhibitStore(ConfigDocumentStore documents) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        load();
    }

    /** 加载抑制规则（失败时按空规则处理）。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取抑制规则失败，按空规则处理", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            rules = parse(data);
        } catch (Exception e) {
            LOG.warn("解析抑制规则失败，按空规则处理", e);
        }
    }

    /** 手工解析为宽松 Map，避免 Jackson 对 record 组件名的大小写敏感问题。 */
    private List<InhibitRule> parse(byte[] data) throws Exception {
        JsonNode root = yaml.readTree(data);
        List<InhibitRule> out = new ArrayList<>();
        if (root == null || !root.isArray()) {
            return out;
        }
        for (JsonNode node : root) {
            out.add(new InhibitRule(
                    asMatchSet(node.get("source")),
                    asMatchSet(node.get("target")),
                    asStringList(node.get("equal"))));
        }
        return out;
    }

    /** 将 JSON 节点解析为 MatchSet（非对象返回空条件）。 */
    private static MatchSet asMatchSet(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new MatchSet(Map.of(), Map.of());
        }
        return new MatchSet(asStringMap(node.get("match")),
                asStringMap(node.get("matchRegex")));
    }

    /** 将 JSON 对象解析为字符串映射。 */
    private static Map<String, String> asStringMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return out;
        }
        node.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
        return out;
    }

    /** 将 JSON 数组解析为字符串列表。 */
    private static List<String> asStringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        node.forEach(v -> out.add(v.asText()));
        return out;
    }

    /** 返回当前规则列表。 */
    public List<InhibitRule> list() {
        return rules;
    }

    /** 全量保存规则并立即生效。 */
    public synchronized void save(List<InhibitRule> incoming) {
        List<InhibitRule> next = incoming == null ? List.of() : List.copyOf(incoming);
        try {
            // 用 Map 写出，字段名与 Go yaml.v3 完全一致（match / matchRegex / equal）。
            List<Map<String, Object>> payload = new ArrayList<>();
            for (InhibitRule r : next) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("source", asMap(r.source()));
                item.put("target", asMap(r.target()));
                item.put("equal", r.equal());
                payload.add(item);
            }
            persister.save(yaml.writeValueAsBytes(payload), "system");
            rules = next;
        } catch (Exception e) {
            throw new IllegalStateException("保存抑制规则失败: " + e.getMessage(), e);
        }
    }

    /** 将 MatchSet 转为 YAML 友好 Map。 */
    private static Map<String, Object> asMap(MatchSet set) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("match", set.match());
        out.put("matchRegex", set.matchRegex());
        return out;
    }
}
