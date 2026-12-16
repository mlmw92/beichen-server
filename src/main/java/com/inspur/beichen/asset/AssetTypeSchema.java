package com.inspur.beichen.asset;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 资产类型模型（asset_types.schema）：运行态字段、关注字段与属性字典。
 *
 * <p>存储与传输使用同一形态；写侧严格校验，读侧对历史坏数据宽松降级为默认。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class AssetTypeSchema {

    /** 内置默认运行态字段（配置为空时生效）。 */
    public static final List<String> DEFAULT_RUNTIME_FIELDS =
            List.of("up", "status", "uptime", "uptimeSeconds");
    /** 模型字段键长度上限。 */
    public static final int MAX_KEY_LEN = 128;

    /** JSON 序列化/反序列化器。 */
    private static final ObjectMapper OM = new ObjectMapper();

    /** 运行态字段：不参与巡检比对。 */
    public List<String> runtimeFields;
    /** 关注字段：非空时只比对这些字段。 */
    public List<String> focusFields;
    /** 属性字典（中文名、单位、类型、枚举、必填提示）。 */
    public Map<String, AttrMeta> attrMeta;
    /** 预留的字段比较容忍配置。 */
    public Map<String, String> tolerance;

    /** 属性说明与约束。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AttrMeta {
        /** 中文名。 */
        public String title;
        /** 单位。 */
        public String unit;
        /** 备注说明。 */
        public String note;
        /** 字段类型：text / number / date / enum / bool。 */
        public String kind;
        /** 枚举取值（仅 kind=enum 时有意义）。 */
        @JsonProperty("enum")
        public List<EnumOption> enumOptions;
        /** 人工值缺失时界面提示（不阻断保存）。 */
        public boolean required;
    }

    /** 枚举字段的一个取值。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EnumOption {
        /** 存入属性的值。 */
        public String value;
        /** 界面显示名。 */
        public String label;

        /** JSON 反序列化用无参构造器。 */
        public EnumOption() {
        }

        /** 构造枚举取值。 */
        public EnumOption(String value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    /** 解析 schema JSON；空值或坏 JSON 按空模型处理（由调用方决定是否记录日志）。 */
    public static AssetTypeSchema decode(String raw) {
        if (raw == null || raw.isBlank() || "{}".equals(raw.trim())) {
            return new AssetTypeSchema();
        }
        try {
            AssetTypeSchema sch = OM.readValue(raw, AssetTypeSchema.class);
            if (sch == null) {
                return new AssetTypeSchema();
            }
            sch.runtimeFields = cleanKeys(sch.runtimeFields);
            sch.focusFields = cleanKeys(sch.focusFields);
            if (sch.attrMeta != null && sch.attrMeta.isEmpty()) {
                sch.attrMeta = null;
            }
            return sch;
        } catch (Exception e) {
            return new AssetTypeSchema();
        }
    }

    /** 序列化为存储 JSON。 */
    public String toJson() {
        try {
            return OM.writeValueAsString(this);
        } catch (Exception e) {
            throw new IllegalStateException("序列化类型模型失败", e);
        }
    }

    /** 生效的运行态字段：未配置时回退内置默认。 */
    public List<String> effectiveRuntimeFields() {
        if (runtimeFields == null || runtimeFields.isEmpty()) {
            return new ArrayList<>(DEFAULT_RUNTIME_FIELDS);
        }
        return new ArrayList<>(runtimeFields);
    }

    /** 运行态字段是否来自内置默认。 */
    public boolean usesDefaultRuntimeFields() {
        return runtimeFields == null || runtimeFields.isEmpty();
    }

    /**
     * 校验并清洗提交的模型：原始提交先严格校验（空白键/冲突等明确拒绝），
     * 再去除空白项与空壳字典条目。
     */
    public static AssetTypeSchema validateAndClean(AssetTypeSchema raw) {
        AssetTypeSchema in = raw == null ? new AssetTypeSchema() : raw;
        if (in.runtimeFields != null) {
            for (String k : in.runtimeFields) {
                validateModelKey(k);
            }
        }
        if (in.focusFields != null) {
            for (String k : in.focusFields) {
                validateModelKey(k);
            }
        }
        if (in.attrMeta != null) {
            for (Map.Entry<String, AttrMeta> e : in.attrMeta.entrySet()) {
                validateModelKey(e.getKey());
                validateAttrMeta(e.getKey(), e.getValue() == null ? new AttrMeta() : e.getValue());
            }
        }
        Set<String> runtime = new LinkedHashSet<>();
        if (in.runtimeFields != null) {
            runtime.addAll(in.runtimeFields);
        }
        if (in.focusFields != null) {
            for (String k : in.focusFields) {
                if (runtime.contains(k)) {
                    throw new IllegalArgumentException(
                            "字段 \"" + k + "\" 不能同时出现在「关注字段」与「运行态字段」里：那两句话自相矛盾");
                }
            }
        }
        AssetTypeSchema clean = new AssetTypeSchema();
        clean.runtimeFields = cleanKeys(in.runtimeFields);
        clean.focusFields = cleanKeys(in.focusFields);
        clean.attrMeta = cleanAttrMeta(in.attrMeta);
        clean.tolerance = in.tolerance;
        return clean;
    }

    /** 校验单个字段键：非空、无首尾空白、长度有界、不含空白或控制字符。 */
    public static void validateModelKey(String key) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) {
            throw new IllegalArgumentException("字段键不能为空");
        }
        if (!k.equals(key)) {
            throw new IllegalArgumentException("字段键 \"" + key + "\" 首尾不能有空白");
        }
        if (k.length() > MAX_KEY_LEN) {
            throw new IllegalArgumentException("字段键 \"" + key + "\" 超过 " + MAX_KEY_LEN + " 个字符");
        }
        for (int i = 0; i < k.length(); i++) {
            char c = k.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalArgumentException("字段键 \"" + key + "\" 不能包含空白或控制字符");
            }
        }
    }

    /** 校验属性字典条目：类型受支持；enum 必须有非空且不重复的取值。 */
    private static void validateAttrMeta(String key, AttrMeta meta) {
        String kind = meta.kind == null ? "" : meta.kind.trim().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "", "text", "number", "date", "enum", "bool":
                break;
            default:
                throw new IllegalArgumentException("字段 " + key + " 的类型 \"" + meta.kind
                        + "\" 不支持（可选：text / number / date / enum / bool）");
        }
        if (!"enum".equals(kind)) {
            if (meta.enumOptions != null && !meta.enumOptions.isEmpty()) {
                throw new IllegalArgumentException("字段 " + key + " 配了枚举取值，但类型不是 enum");
            }
            return;
        }
        if (meta.enumOptions == null || meta.enumOptions.isEmpty()) {
            throw new IllegalArgumentException("字段 " + key + " 的类型是 enum，至少要有一个取值");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (EnumOption opt : meta.enumOptions) {
            String v = opt == null || opt.value == null ? "" : opt.value.trim();
            if (v.isEmpty()) {
                throw new IllegalArgumentException("字段 " + key + " 的枚举取值不能为空");
            }
            if (!seen.add(v)) {
                throw new IllegalArgumentException("字段 " + key + " 的枚举取值 \"" + v + "\" 重复");
            }
        }
    }

    /** 去空白、去重并保持首次出现顺序；空列表归一为 null。 */
    private static List<String> cleanKeys(List<String> in) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String k : in) {
            String v = k == null ? "" : k.trim();
            if (!v.isEmpty()) {
                seen.add(v);
            }
        }
        return seen.isEmpty() ? null : new ArrayList<>(seen);
    }

    /** 清洗属性字典：去掉空键、空壳条目与空枚举取值。 */
    private static Map<String, AttrMeta> cleanAttrMeta(Map<String, AttrMeta> in) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        Map<String, AttrMeta> out = new LinkedHashMap<>();
        for (Map.Entry<String, AttrMeta> e : in.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            AttrMeta src = e.getValue() == null ? new AttrMeta() : e.getValue();
            AttrMeta meta = new AttrMeta();
            meta.title = trimToNull(src.title);
            meta.unit = trimToNull(src.unit);
            meta.note = trimToNull(src.note);
            String kind = trimToNull(src.kind);
            meta.kind = kind == null ? null : kind.toLowerCase(Locale.ROOT);
            meta.enumOptions = cleanEnum(src.enumOptions);
            meta.required = src.required;
            if (key.isEmpty() || isBlank(meta)) {
                continue;
            }
            out.put(key, meta);
        }
        return out.isEmpty() ? null : out;
    }

    /** 清洗枚举取值列表。 */
    private static List<EnumOption> cleanEnum(List<EnumOption> in) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        List<EnumOption> out = new ArrayList<>();
        for (EnumOption opt : in) {
            if (opt == null) {
                continue;
            }
            String v = trimToNull(opt.value);
            if (v == null) {
                continue;
            }
            out.add(new EnumOption(v, trimToNull(opt.label)));
        }
        return out.isEmpty() ? null : out;
    }

    /** 判断属性字典条目是否什么都没配置。 */
    private static boolean isBlank(AttrMeta m) {
        return m.title == null && m.unit == null && m.note == null && m.kind == null
                && (m.enumOptions == null || m.enumOptions.isEmpty()) && !m.required;
    }

    /** 去首尾空白；空串返回 null。 */
    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String v = s.trim();
        return v.isEmpty() ? null : v;
    }

    /** 按字段字典校验一个人工值；空值一律放行。 */
    public static void validateAttrValue(String key, AttrMeta meta, String value) {
        if (meta == null || value == null) {
            return;
        }
        String v = value.trim();
        if (v.isEmpty()) {
            return;
        }
        String kind = meta.kind == null ? "" : meta.kind.trim().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "number":
                try {
                    Double.parseDouble(v);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("字段 " + key + " 需要是数字（当前 \"" + value + "\"）");
                }
                break;
            case "date":
                if (!isDateLike(v)) {
                    throw new IllegalArgumentException(
                            "字段 " + key + " 需要是 YYYY-MM-DD 形式的日期（当前 \"" + value + "\"）");
                }
                break;
            case "bool":
                String lv = v.toLowerCase(Locale.ROOT);
                if (!"true".equals(lv) && !"false".equals(lv)) {
                    throw new IllegalArgumentException(
                            "字段 " + key + " 需要是 true 或 false（当前 \"" + value + "\"）");
                }
                break;
            case "enum":
                List<String> allowed = new ArrayList<>();
                if (meta.enumOptions != null) {
                    for (EnumOption opt : meta.enumOptions) {
                        if (opt != null && opt.value != null && opt.value.trim().equals(v)) {
                            return;
                        }
                        if (opt != null && opt.value != null && !opt.value.trim().isEmpty()) {
                            allowed.add(opt.value.trim());
                        }
                    }
                }
                throw new IllegalArgumentException("字段 " + key + " 的取值不在枚举内（当前 \"" + value
                        + "\"；可选：" + String.join(" / ", allowed) + "）");
            default:
                break;
        }
    }

    /** 判断是否为可理解的日期：YYYY-MM-DD 或 RFC3339。 */
    private static boolean isDateLike(String v) {
        try {
            LocalDate.parse(v);
            return true;
        } catch (DateTimeParseException ignored) {
        }
        try {
            Instant.parse(v);
            return true;
        } catch (DateTimeParseException ignored) {
        }
        return false;
    }

    /** 找疑似同义键：按「小写 + 去分隔符」归一后相同、但写法不同的键归组。 */
    public static List<List<String>> synonymGroups(List<String> keys) {
        Map<String, List<String>> buckets = new LinkedHashMap<>();
        for (String k : keys) {
            String n = normalizeKey(k);
            if (n.isEmpty()) {
                continue;
            }
            buckets.computeIfAbsent(n, x -> new ArrayList<>()).add(k);
        }
        List<List<String>> out = new ArrayList<>();
        for (List<String> group : buckets.values()) {
            if (group.size() > 1) {
                out.add(group);
            }
        }
        return out;
    }

    /** 归一属性键用于疑似同义判定：小写并去掉分隔符与空白。 */
    private static String normalizeKey(String k) {
        if (k == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (char c : k.trim().toLowerCase(Locale.ROOT).toCharArray()) {
            if (c == '_' || c == '-' || c == '.' || c == ':' || Character.isWhitespace(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
