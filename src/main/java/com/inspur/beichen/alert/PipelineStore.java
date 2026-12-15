package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 告警事件管道：保存即热生效的 relabel / enrich / 消息模板。
 *
 * <p>与 Go 版同命名空间 {@code alert_pipeline}；relabel 与 enrich 作用于事件副本的标签视图，
 * 消息模板按渠道在派发阶段渲染。配置为空时全链路直通，不改变原有通知行为。</p>
 */
public class PipelineStore {

    private static final Logger LOG = LoggerFactory.getLogger(PipelineStore.class);
    /** 配置文档命名空间，与 Go 版一致。 */
    public static final String NAMESPACE = "alert_pipeline";
    /** 时间戳模板输出格式。 */
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 模板表达式占位符：{{ ... }}，允许跨行。 */
    private static final Pattern EXPRESSION = Pattern.compile("\\{\\{\\s*(.*?)\\s*\\}\\}", Pattern.DOTALL);

    /** 配置文档持久化器。 */
    private final ConfigDocumentPersister persister;
    /** YAML 序列化器（忽略未知字段，尽量少用引号以兼容 Go 版）。 */
    private final YAMLMapper yaml = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build();
    /** 当前生效的管道配置，volatile 保证热更新后各线程可见。 */
    private volatile PipelineConfig config = new PipelineConfig();

    /**
     * 从配置文档存储加载管道配置。
     *
     * @param documents 配置文档存储
     */
    public PipelineStore(ConfigDocumentStore documents) {
        this.persister = new ConfigDocumentPersister(documents, NAMESPACE, null, "yaml");
        load();
    }

    /** 仅内存生效的预览管道；不持有持久化后端，保存会抛异常。 */
    private PipelineStore(PipelineConfig preview) {
        this.persister = null;
        this.config = preview;
    }

    /**
     * 构造内存预览管道：校验配置但不落库，用于预览接口。
     *
     * @param cfg 待预览配置，null 时使用空配置
     * @return 预览用 PipelineStore
     */
    public static PipelineStore preview(PipelineConfig cfg) {
        PipelineConfig next = cfg == null ? new PipelineConfig() : cfg;
        validate(next);
        return new PipelineStore(next);
    }

    /** 读取并解析持久化配置；失败时记录告警并保留空管道。 */
    private void load() {
        byte[] data;
        try {
            data = persister.load();
        } catch (RuntimeException e) {
            LOG.warn("读取告警管道配置失败，使用空管道", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            PipelineConfig loaded = yaml.readValue(data, PipelineConfig.class);
            if (loaded != null) {
                validate(loaded);
                config = loaded;
            }
        } catch (Exception e) {
            LOG.warn("解析告警管道配置失败，使用空管道", e);
        }
    }

    /** 返回当前生效的管道配置。 */
    public PipelineConfig get() {
        return config;
    }

    /** 校验并保存配置；校验失败时抛 IllegalArgumentException，由接口转成 400。 */
    public void save(PipelineConfig incoming) {
        PipelineConfig next = incoming == null ? new PipelineConfig() : incoming;
        validate(next);
        if (persister == null) {
            throw new IllegalStateException("预览管道不能保存");
        }
        try {
            persister.save(yaml.writeValueAsBytes(next), "system");
        } catch (Exception e) {
            throw new IllegalStateException("保存告警管道配置失败: " + e.getMessage(), e);
        }
        config = next;
    }

    /** 校验 relabel 操作符、正则与模板，并编译运行期复用的正则。 */
    public static void validate(PipelineConfig cfg) {
        if (cfg == null) {
            return;
        }
        if (cfg.relabels == null) {
            cfg.relabels = new ArrayList<>();
        }
        if (cfg.enrich == null) {
            cfg.enrich = new ArrayList<>();
        }
        if (cfg.templates == null) {
            cfg.templates = new ArrayList<>();
        }
        for (int i = 0; i < cfg.relabels.size(); i++) {
            RelabelRule r = cfg.relabels.get(i);
            if (r == null) {
                throw new IllegalArgumentException("relabels[" + i + "]: 不能为空");
            }
            switch (r.op == null ? "" : r.op) {
                case RelabelRule.OP_RENAME -> require(!isBlank(r.source) && !isBlank(r.target),
                        "relabels[" + i + "]: rename 需要 source 与 target");
                case RelabelRule.OP_DELETE -> require(!isBlank(r.source),
                        "relabels[" + i + "]: delete 需要 source");
                case RelabelRule.OP_REPLACE -> {
                    require(!isBlank(r.source), "relabels[" + i + "]: replace 需要 source");
                    try {
                        r.compiledPattern = Pattern.compile(r.pattern == null ? "" : r.pattern);
                    } catch (RuntimeException e) {
                        throw new IllegalArgumentException("relabels[" + i + "]: 正则非法: " + e.getMessage(), e);
                    }
                }
                case RelabelRule.OP_SET -> require(!isBlank(r.target),
                        "relabels[" + i + "]: set 需要 target");
                default -> throw new IllegalArgumentException("relabels[" + i + "]: 未知操作 " + r.op
                        + "（支持 rename/delete/replace/set）");
            }
            validateWhen(r.when, "relabels[" + i + "].when");
        }
        for (int i = 0; i < cfg.enrich.size(); i++) {
            EnrichRule e = cfg.enrich.get(i);
            if (e == null || isBlank(e.target)) {
                throw new IllegalArgumentException("enrich[" + i + "]: 需要 target");
            }
            validateWhen(e.when, "enrich[" + i + "].when");
        }
        for (int i = 0; i < cfg.templates.size(); i++) {
            TemplateRule t = cfg.templates.get(i);
            if (t == null || isBlank(t.template)) {
                throw new IllegalArgumentException("templates[" + i + "]: template 不能为空");
            }
            Matcher m = EXPRESSION.matcher(t.template);
            int cursor = 0;
            while (m.find()) {
                require(m.start() >= cursor, "templates[" + i + "]: 模板括号未闭合");
                validateExpression(m.group(1), "templates[" + i + "]");
                cursor = m.end();
            }
            require(cursor == t.template.length() || !t.template.substring(cursor).contains("{{"),
                    "templates[" + i + "]: 模板括号未闭合");
            validateWhen(t.when, "templates[" + i + "].when");
        }
    }

    /** 模板只支持事件字段、{@code index .Labels "k"} 与 {@code ts 表达式}；其余语法明确拒绝。 */
    /** 校验单个模板表达式：支持事件字段、index .Labels "k" 与 ts 表达式。 */
    private static void validateExpression(String raw, String prefix) {
        String expr = raw == null ? "" : raw.trim();
        if (expr.startsWith("ts ")) {
            validateExpression(expr.substring(3), prefix);
            return;
        }
        if (expr.startsWith("index ")) {
            require(INDEX_LABELS.matcher(expr.substring(6).trim()).matches(),
                    prefix + ": index 语法应为 {{index .Labels \"key\"}}");
            return;
        }
        require(FIELDS.contains(expr), prefix + ": 不支持的模板表达式 {{" + expr + "}}");
    }

    /** index 表达式语法：index .Labels "key"。 */
    private static final Pattern INDEX_LABELS =
            Pattern.compile("^\\.Labels\\s+[\"']([^\"']+)[\"']$");

    /** 模板支持的事件字段白名单。 */
    private static final java.util.Set<String> FIELDS = java.util.Set.of(
            ".ID", ".RuleID", ".RuleName", ".Node", ".NodeIP", ".Instance", ".Metric",
            ".Value", ".Operator", ".Threshold", ".Severity", ".State", ".Message",
            ".StartsAt", ".EndsAt");

    /** 校验 MatchSet 中的正则条件可编译。 */
    private static void validateWhen(MatchSet when, String prefix) {
        if (when == null || when.matchRegex() == null) {
            return;
        }
        for (Map.Entry<String, String> e : when.matchRegex().entrySet()) {
            try {
                Pattern.compile(e.getValue());
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException(prefix + ": 正则条件 " + e.getKey()
                        + " 非法: " + ex.getMessage(), ex);
            }
        }
    }

    /** 断言条件成立，否则抛出带说明的 IllegalArgumentException。 */
    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    /** 判断字符串是否为 null 或全空白。 */
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 由事件字段派生内置标签，再叠加事件已有标签（显式值优先）。 */
    static Map<String, String> deriveLabels(AlertEvent event) {
        Map<String, String> labels = new LinkedHashMap<>();
        put(labels, "name", event.ruleName());
        put(labels, "rule", event.ruleId());
        put(labels, "node", event.node());
        put(labels, "instance", event.instance());
        put(labels, "severity", event.severity());
        put(labels, "metric", event.metric());
        if (event.labels() != null) {
            labels.putAll(event.labels());
        }
        return labels;
    }

    /** 仅在值非空时写入标签，避免空标签覆盖有效值。 */
    private static void put(Map<String, String> labels, String key, String value) {
        if (value != null && !value.isEmpty()) {
            labels.put(key, value);
        }
    }

    /** 返回应用 relabel + enrich 后的事件副本；原事件不被修改。 */
    public AlertEvent apply(AlertEvent event) {
        PipelineConfig cfg = config;
        if (cfg.relabels.isEmpty() && cfg.enrich.isEmpty()) {
            return event;
        }
        Map<String, String> labels = deriveLabels(event);
        for (RelabelRule r : cfg.relabels) {
            if (!whenMatches(r.when, labels)) {
                continue;
            }
            switch (r.op) {
                case RelabelRule.OP_RENAME -> {
                    if (labels.containsKey(r.source)) {
                        labels.put(r.target, labels.remove(r.source));
                    }
                }
                case RelabelRule.OP_DELETE -> labels.remove(r.source);
                case RelabelRule.OP_REPLACE -> {
                    if (r.compiledPattern != null && labels.containsKey(r.source)) {
                        labels.put(r.source, r.compiledPattern.matcher(labels.get(r.source))
                                .replaceAll(r.replace == null ? "" : r.replace));
                    }
                }
                case RelabelRule.OP_SET -> {
                    if (isBlank(r.source) || labels.containsKey(r.source)) {
                        labels.put(r.target, r.value == null ? "" : r.value);
                    }
                }
                default -> LOG.warn("跳过未知 relabel 操作: {}", r.op);
            }
        }
        for (EnrichRule e : cfg.enrich) {
            if (whenMatches(e.when, labels)) {
                labels.put(e.target, e.value == null ? "" : e.value);
            }
        }
        return event.toBuilder().labels(labels).build();
    }

    /** 判断 MatchSet 是否匹配标签视图；when 为空视为匹配。 */
    private static boolean whenMatches(MatchSet when, Map<String, String> labels) {
        return when == null || when.matches(labels);
    }

    /** 渠道专属模板优先于通用模板；未命中、渲染失败或结果为空时回退原描述。 */
    public String renderMessage(AlertEvent event, String channel) {
        PipelineConfig cfg = config;
        if (cfg.templates.isEmpty()) {
            return event.message();
        }
        TemplateRule generic = null;
        TemplateRule selected = null;
        for (TemplateRule t : cfg.templates) {
            if (!templateMatches(t, event)) {
                continue;
            }
            if (!isBlank(t.channel) && t.channel.equals(channel)) {
                if (selected == null) {
                    selected = t;
                }
            } else if (isBlank(t.channel) && generic == null) {
                generic = t;
            }
        }
        TemplateRule pick = selected == null ? generic : selected;
        if (pick == null) {
            return event.message();
        }
        try {
            String out = render(pick.template, event).trim();
            return out.isEmpty() ? event.message() : out;
        } catch (RuntimeException e) {
            LOG.warn("告警消息模板渲染失败，回退内置描述: template={}, rule={}", pick.name, event.ruleId(), e);
            return event.message();
        }
    }

    /** 判断模板规则是否适用于该事件：级别、规则 ID（前缀匹配）与 when 条件都需命中。 */
    private static boolean templateMatches(TemplateRule t, AlertEvent event) {
        if (t.severity != null && !t.severity.isEmpty() && !t.severity.contains(event.severity())) {
            return false;
        }
        if (t.ruleIds != null && !t.ruleIds.isEmpty()) {
            boolean hit = false;
            for (String id : t.ruleIds) {
                if (event.ruleId().equals(id) || (id != null && event.ruleId().startsWith(id))) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                return false;
            }
        }
        return whenMatches(t.when, event.labels() == null ? Map.of() : event.labels());
    }

    /** 渲染模板：逐个替换 {{ ... }} 占位符为求值结果。 */
    private static String render(String template, AlertEvent event) {
        Matcher m = EXPRESSION.matcher(template);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(evaluate(m.group(1).trim(), event)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** 对单个模板表达式求值：ts 包装时间戳、index 取标签、其余按事件字段白名单取值。 */
    private static String evaluate(String expr, AlertEvent event) {
        if (expr.startsWith("ts ")) {
            return formatTs(evaluate(expr.substring(3).trim(), event));
        }
        if (expr.startsWith("index ")) {
            Matcher labels = Pattern.compile("^\\.Labels\\s+[\"']([^\"']+)[\"']$").matcher(expr.substring(6).trim());
            if (labels.matches()) {
                Map<String, String> view = event.labels() == null ? Map.of() : event.labels();
                return view.getOrDefault(labels.group(1), "");
            }
            return "";
        }
        return switch (expr) {
            case ".ID" -> event.id();
            case ".RuleID" -> event.ruleId();
            case ".RuleName" -> event.ruleName();
            case ".Node" -> event.node();
            case ".NodeIP" -> event.nodeIp() == null ? "" : event.nodeIp();
            case ".Instance" -> event.instance();
            case ".Metric" -> event.metric();
            case ".Value" -> String.format(Locale.ROOT, "%.2f", event.value());
            case ".Operator" -> event.operator();
            case ".Threshold" -> String.format(Locale.ROOT, "%.2f", event.threshold());
            case ".Severity" -> event.severity();
            case ".State" -> event.state();
            case ".Message" -> event.message();
            case ".StartsAt" -> String.valueOf(event.startsAt());
            case ".EndsAt" -> String.valueOf(event.endsAt());
            default -> "";
        };
    }

    /** 将毫秒时间戳格式化为本地时间字符串；非法或非正数返回空字符串。 */
    private static String formatTs(String millis) {
        try {
            long value = Long.parseLong(millis);
            if (value <= 0) {
                return "";
            }
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(value), ZoneId.systemDefault())
                    .format(TIME);
        } catch (RuntimeException e) {
            return "";
        }
    }
}
