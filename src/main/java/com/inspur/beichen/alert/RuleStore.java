package com.inspur.beichen.alert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.host.MiddlewareTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 告警规则存储，持久化到配置文档 {@code alert_rules}，播种记录存
 * {@code alert_rules_seed}，与 Go 版同命名空间、同 YAML 信封（明文）。
 *
 * <p>字段名按全小写写出（yaml.v3 的默认命名），并开启大小写不敏感读取，
 * 因此两版可以互相读取对方写下的文档。</p>
 */
public class RuleStore {

    private static final Logger LOG = LoggerFactory.getLogger(RuleStore.class);

    /** 规则配置文档命名空间。 */
    public static final String NAMESPACE = "alert_rules";
    /** 内置规则播种记录命名空间。 */
    public static final String SEED_NAMESPACE = "alert_rules_seed";

    /** 规则不存在（更新/删除时）。 */
    public static class NotFoundException extends RuntimeException {
        /** 构造异常。 */
        public NotFoundException() {
            super("rule not found");
        }
    }

    /**
     * 导入结果统计。
     *
     * @param created 新建规则数
     * @param updated 更新规则数
     */
    public record ImportResult(int created, int updated) {
    }

    /** 规则配置持久化器。 */
    private final ConfigDocumentPersister persister;
    /** 播种记录持久化器。 */
    private final ConfigDocumentPersister seedPersister;
    /** 时钟源。 */
    private final LongSupplier clock;
    /** 规则文档 YAML 序列化器（小写命名、大小写不敏感读取）。 */
    private final YAMLMapper yaml;

    /** 内存中的规则表，键为规则 ID。 */
    private final Map<String, AlertRule> rules = new LinkedHashMap<>();
    /** 规则文档是否尚不存在（全新安装判定）。 */
    private boolean docMissing;
    /** 读取/解析失败原因；非空时禁止写入以免覆盖原数据。 */
    private RuntimeException loadError;

    /**
     * 使用系统时钟构造存储。
     *
     * @param persister     规则配置持久化器
     * @param seedPersister 播种记录持久化器
     */
    public RuleStore(ConfigDocumentPersister persister, ConfigDocumentPersister seedPersister) {
        this(persister, seedPersister, System::currentTimeMillis);
    }

    /**
     * 构造存储并加载规则、执行默认规则播种。
     *
     * @param persister     规则配置持久化器
     * @param seedPersister 播种记录持久化器
     * @param clock         时钟源
     */
    public RuleStore(ConfigDocumentPersister persister, ConfigDocumentPersister seedPersister,
                     LongSupplier clock) {
        this.persister = persister;
        this.seedPersister = seedPersister;
        this.clock = clock;
        this.yaml = YAMLMapper.builder()
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
                .build();
        this.yaml.setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CASE);
        load();
        seedDefaults();
    }

    /** 从配置文档加载规则；读取或解析失败时记录 loadError 并禁止后续写入。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            // 读失败不是「空库」：内存保持为空但禁止写入，否则会用空集合覆盖库里的原文档。
            loadError = e;
            LOG.error("读取告警规则失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            docMissing = true;
            return;
        }
        try {
            List<AlertRule> list = yaml.readValue(data, new TypeReference<List<AlertRule>>() {
            });
            if (list == null) {
                return;
            }
            for (AlertRule r : list) {
                String id = r.id().isEmpty() ? "r-" + Long.toString(r.createdAt(), 36) : r.id();
                rules.put(id, r.withId(id));
            }
        } catch (Exception e) {
            loadError = new IllegalStateException("解析告警规则文档失败", e);
            LOG.error("解析告警规则文档失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /** 按播种记录补充尚未播种过的内置规则，避免用户删除的内置规则被复活。 */
    private void seedDefaults() {
        if (loadError != null) {
            return;
        }
        List<String> seedNames = AlertTemplates.seededNames();
        Set<String> seeded = new HashSet<>();
        boolean markerMissing;
        try {
            byte[] data = seedPersister.load();
            if (data == null) {
                markerMissing = true;
            } else {
                markerMissing = false;
                List<String> names = yaml.readValue(data, new TypeReference<List<String>>() {
                });
                if (names != null) {
                    seeded.addAll(names);
                }
            }
        } catch (Exception e) {
            LOG.warn("读取告警规则播种记录失败（按未播种处理）", e);
            markerMissing = false;
        }

        if (docMissing) {
            // 全新安装：规则文档尚不存在，忽略可能残留的播种记录，全部写入。
            seeded.clear();
        } else if (markerMissing) {
            // 升级到「播种记录入库」的第一个版本：无法区分用户删过哪条内置规则，
            // 按「都已播种」处理，避免把用户删掉的规则一次性复活。
            saveSeedMarker(seedNames);
            return;
        }

        Set<String> existingNames = new HashSet<>();
        for (AlertRule r : rules.values()) {
            existingNames.add(r.name());
        }

        long now = clock.getAsLong();
        int added = 0;
        int index = 0;
        for (AlertRule template : AlertTemplates.defaults()) {
            if (!seedNames.contains(template.name())) {
                index++;
                continue;
            }
            if (seeded.contains(template.name()) || existingNames.contains(template.name())) {
                index++;
                continue;
            }
            long idNum = now + index;
            String id;
            do {
                id = "r-" + Long.toString(idNum, 36);
                idNum++;
            } while (rules.containsKey(id));
            rules.put(id, template.withIdentity(id, now));
            added++;
            index++;
        }
        if (added > 0) {
            persist();
        }
        saveSeedMarker(seedNames);
    }

    /** 持久化已播种规则名列表；失败只记录告警。 */
    private void saveSeedMarker(List<String> names) {
        try {
            seedPersister.save(yaml.writeValueAsBytes(names), "system");
        } catch (Exception e) {
            LOG.warn("写入告警规则播种记录失败", e);
        }
    }

    /** 若加载失败则抛出异常，阻止写入覆盖原有文档。 */
    private void requireWritable() {
        if (loadError != null) {
            throw new IllegalStateException("规则存储读取失败，已禁止写入", loadError);
        }
    }

    /** 把当前全部规则按创建时间倒序写回配置文档。 */
    private void persist() {
        List<AlertRule> list = new ArrayList<>(rules.values());
        sortByCreatedDesc(list);
        try {
            persister.save(yaml.writeValueAsBytes(list), "system");
        } catch (Exception e) {
            throw new IllegalStateException("写入告警规则失败", e);
        }
    }

    /** 按创建时间倒序、再按 ID 倒序排列规则。 */
    private static void sortByCreatedDesc(List<AlertRule> list) {
        list.sort(Comparator.comparingLong(AlertRule::createdAt).reversed()
                .thenComparing(Comparator.comparing(AlertRule::id).reversed()));
    }

    /** 全部规则，按创建时间倒序；同一时间按 ID 倒序。 */
    public synchronized List<AlertRule> list() {
        List<AlertRule> out = new ArrayList<>(rules.values());
        sortByCreatedDesc(out);
        return out;
    }

    /** 按 ID 查询单条规则。 */
    public synchronized Optional<AlertRule> get(String id) {
        return Optional.ofNullable(rules.get(id));
    }

    /** 创建规则，自动生成 ID 与时间戳。 */
    public synchronized AlertRule create(AlertRule rule) {
        requireWritable();
        long now = clock.getAsLong();
        String id = rule.id().isEmpty() ? "r-" + Long.toString(now, 36) : rule.id();
        AlertRule created = rule.withIdentity(id, now);
        rules.put(id, created);
        persist();
        return created;
    }

    /** 更新已存在的规则，保留原创建时间并刷新更新时间；不存在抛出 {@link NotFoundException}。 */
    public synchronized void update(AlertRule rule) {
        requireWritable();
        AlertRule existing = rules.get(rule.id());
        if (existing == null) {
            throw new NotFoundException();
        }
        long created = rule.createdAt() == 0 ? existing.createdAt() : rule.createdAt();
        rules.put(rule.id(), rule.withTimestamps(created, clock.getAsLong()));
        persist();
    }

    /** 删除指定规则；不存在抛出 {@link NotFoundException}。 */
    public synchronized void delete(String id) {
        requireWritable();
        if (rules.remove(id) == null) {
            throw new NotFoundException();
        }
        persist();
    }

    /**
     * 导入规则。replace=true 先清空再逐条创建；否则按 ID 合并：
     * 已存在的更新字段并保留原创建时间，不存在的创建。
     */
    public synchronized ImportResult importRules(List<AlertRule> incoming, boolean replace) {
        requireWritable();
        Set<String> seen = new HashSet<>();
        for (AlertRule r : incoming) {
            validate(r);
            if (!r.id().isEmpty() && !seen.add(r.id())) {
                throw new IllegalArgumentException("导入数据包含重复规则 ID: " + r.id());
            }
        }
        if (replace) {
            rules.clear();
        }
        long now = clock.getAsLong();
        int created = 0;
        int updated = 0;
        for (AlertRule r : incoming) {
            String id = r.id().isEmpty() ? "r-" + Long.toString(now, 36) : r.id();
            AlertRule existing = rules.get(id);
            if (existing != null) {
                rules.put(id, r.withId(id).withTimestamps(existing.createdAt(), now));
                updated++;
            } else {
                long createdAt = r.createdAt() == 0 ? now : r.createdAt();
                rules.put(id, r.withId(id).withTimestamps(createdAt, now));
                created++;
            }
        }
        persist();
        return new ImportResult(created, updated);
    }

    // ---- 校验 ----

    /** 合法告警级别集合。 */
    private static final Set<String> SEVERITIES = Set.of("critical", "warning", "info");
    /** 合法比较运算符集合。 */
    private static final Set<String> OPERATORS = Set.of(">", ">=", "<", "<=", "==", "!=");
    /** 合法通知渠道集合。 */
    private static final Set<String> CHANNELS = Set.of("email", "webhook", "dingtalk", "feishu", "wecom");
    /** 合法安全事件类别集合。 */
    private static final Set<String> SECURITY_CATEGORIES = Set.of(
            "ssh_bruteforce", "ssh_audit", "fim", "process_anomaly", "sudo_audit", "cat_ban");

    /** 校验来自 API/导入的数据，避免非法规则被持久化后以「立即触发」运行。 */
    public static void validate(AlertRule r) {
        if (r.name().trim().isEmpty()) {
            throw new IllegalArgumentException("规则名称不能为空");
        }
        if (!SEVERITIES.contains(r.severity())) {
            throw new IllegalArgumentException("无效告警级别: \"" + r.severity() + "\"");
        }
        String type = r.type() == null ? "" : r.type();
        String category = r.category() == null ? "" : r.category();
        switch (type) {
            case "", "threshold" -> {
                if (r.metric().isEmpty()) {
                    throw new IllegalArgumentException("阈值规则必须设置指标");
                }
                if (!OPERATORS.contains(r.operator())) {
                    throw new IllegalArgumentException("无效运算符: \"" + r.operator() + "\"");
                }
            }
            case AlertRule.TYPE_NODE_OFFLINE -> {
            }
            case AlertRule.TYPE_SERVICE_DOWN, AlertRule.TYPE_ROLE_CHANGE, AlertRule.TYPE_CLUSTER_FAULT -> {
                if (!MiddlewareTypes.known(r.service())) {
                    throw new IllegalArgumentException("无效中间件类型: \"" + r.service() + "\"");
                }
            }
            case AlertRule.TYPE_SECURITY_EVENT -> {
                if (!category.isEmpty() && !SECURITY_CATEGORIES.contains(category)) {
                    throw new IllegalArgumentException("无效安全事件类别: \"" + category + "\"");
                }
            }
            case AlertRule.TYPE_PROMQL -> {
                if (r.expr() == null || r.expr().trim().isEmpty()) {
                    throw new IllegalArgumentException("PromQL 规则必须填写表达式");
                }
            }
            default -> throw new IllegalArgumentException("无效规则类型: \"" + type + "\"");
        }
        if (!r.scope().isEmpty() && !r.scope().equals("all") && !r.scope().equals("specified")) {
            throw new IllegalArgumentException("无效作用范围: \"" + r.scope() + "\"");
        }
        if (r.scope().equals("specified") && (r.nodes() == null || r.nodes().isEmpty())) {
            throw new IllegalArgumentException("指定主机范围不能为空");
        }
        if (!r.forDuration().isEmpty() && !r.forDuration().equals("0")
                && !validDuration(r.forDuration())) {
            throw new IllegalArgumentException("无效持续时间: \"" + r.forDuration() + "\"");
        }
        if (r.notifyChannels() != null) {
            for (String ch : r.notifyChannels()) {
                if (!CHANNELS.contains(ch)) {
                    throw new IllegalArgumentException("无效通知渠道: \"" + ch + "\"");
                }
            }
        }
        if (r.quietPeriods() != null) {
            for (QuietPeriod q : r.quietPeriods()) {
                if (!validHHMM(q.start()) || !validHHMM(q.end())) {
                    throw new IllegalArgumentException(
                            "无效静默时间: \"" + q.start() + "\"-\"" + q.end() + "\"");
                }
            }
        }
        if (r.escalation() != null) {
            Escalation e = r.escalation();
            if (e.afterMinutes() < 0 || e.repeatMinutes() < 0) {
                throw new IllegalArgumentException("升级时间不能为负数");
            }
            if (e.channels() != null) {
                for (String ch : e.channels()) {
                    if (!CHANNELS.contains(ch)) {
                        throw new IllegalArgumentException("无效升级通知渠道: \"" + ch + "\"");
                    }
                }
            }
        }
    }

    /** 按 Go time.ParseDuration 的语法校验：[-+]?([0-9]*(\.[0-9]*)?[a-z]+)+，且不允许负值。 */
    static boolean validDuration(String value) {
        if (value.isEmpty()) {
            return false;
        }
        if (value.equals("0")) {
            return true;
        }
        int i = 0;
        boolean any = false;
        while (i < value.length()) {
            int start = i;
            while (i < value.length() && (Character.isDigit(value.charAt(i)) || value.charAt(i) == '.')) {
                i++;
            }
            if (i == start) {
                return false;
            }
            int unitStart = i;
            while (i < value.length() && Character.isLetter(value.charAt(i))) {
                i++;
            }
            String unit = value.substring(unitStart, i);
            if (!unit.equals("ns") && !unit.equals("us") && !unit.equals("µs")
                    && !unit.equals("ms") && !unit.equals("s") && !unit.equals("m") && !unit.equals("h")) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** "HH:MM"，小时 0-23、分钟 0-59。 */
    static boolean validHHMM(String value) {
        if (value == null || value.length() != 5 || value.charAt(2) != ':') {
            return false;
        }
        for (int i : new int[]{0, 1, 3, 4}) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        int h = Integer.parseInt(value.substring(0, 2));
        int m = Integer.parseInt(value.substring(3, 5));
        return h >= 0 && h <= 23 && m >= 0 && m <= 59;
    }
}
