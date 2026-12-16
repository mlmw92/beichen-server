package com.inspur.beichen.alert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 告警通知派发：按规则声明的渠道发送，未启用或未声明的渠道跳过。
 *
 * <p>与 Go 版一致，通知失败只记日志、不影响告警入库；邮件测试接口会把
 * SMTP 错误原样返回给调用方，便于排查配置。</p>
 */
public class Notifier implements Consumer<AlertEvent> {

    private static final Logger LOG = LoggerFactory.getLogger(Notifier.class);
    /** 通知文本中的时间格式（系统时区）。 */
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    /** JSON 序列化器。 */
    private static final ObjectMapper JSON = new ObjectMapper();
    /** HTTP 连接与请求超时时间。 */
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** 通知渠道配置存储。 */
    private final NotifyStore store;
    /** HTTP 客户端，用于 Webhook 与机器人推送。 */
    private final HttpClient http;
    /** 邮件发送传输层。 */
    private final MailTransport mail;
    /** 异步派发线程池。 */
    private final Executor executor;
    /** 事件管道（可选），用于标签改写与消息模板渲染。 */
    private PipelineStore pipeline;
    /** 分组配置（可选），用于收敛判定。 */
    private GroupingStore grouping;
    /** 自监控收集器（可选），按渠道统计通知成功与失败。 */
    private volatile com.inspur.beichen.selfmon.SelfMonitor monitor;

    /** 注入自监控收集器。 */
    public void setMonitor(com.inspur.beichen.selfmon.SelfMonitor monitor) {
        this.monitor = monitor;
    }

    /** 记录一次通知结果到自监控（monitor 为空时跳过）。 */
    private void recordNotify(String channel, Exception error) {
        com.inspur.beichen.selfmon.SelfMonitor m = monitor;
        if (m != null) {
            m.addNotify(channel, error);
        }
    }

    /**
     * 构造通知器，使用默认 HTTP 客户端、SMTP 传输与后台线程池。
     *
     * @param store 通知配置存储
     */
    public Notifier(NotifyStore store) {
        this(store, HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(TIMEOUT)
                        .build(),
                new SmtpMailTransport(), defaultExecutor());
    }

    /**
     * 测试与依赖注入用构造器。
     *
     * @param store    通知配置存储
     * @param http     HTTP 客户端
     * @param mail     邮件传输层
     * @param executor 异步执行器
     */
    Notifier(NotifyStore store, HttpClient http, MailTransport mail, Executor executor) {
        this.store = store;
        this.http = http;
        this.mail = mail;
        this.executor = executor;
    }

    /** 注入事件管道；未注入时保持原有通知行为。 */
    public void setPipelineStore(PipelineStore pipeline) {
        this.pipeline = pipeline;
    }

    /** 注入分组配置；收敛开启时批量通知合并为「头部 + 摘要」。 */
    public void setGroupingStore(GroupingStore grouping) {
        this.grouping = grouping;
    }

    /** 若注入了管道则应用 relabel/enrich，否则原样返回。 */
    private AlertEvent applyPipeline(AlertEvent event) {
        return pipeline == null ? event : pipeline.apply(event);
    }

    /** 渲染指定渠道的消息模板，未注入管道时返回原消息。 */
    private String render(AlertEvent event, String channel) {
        return pipeline == null ? event.message() : pipeline.renderMessage(event, channel);
    }

    /** 返回消息按渠道模板渲染后的事件副本；消息未变化时复用原对象。 */
    private AlertEvent forChannel(AlertEvent event, String channel) {
        String message = render(event, channel);
        return message.equals(event.message()) ? event : event.toBuilder().message(message).build();
    }

    /** 创建守护线程通知线程池（2 线程，线程名 alert-notify）。 */
    private static Executor defaultExecutor() {
        return Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "alert-notify");
            t.setDaemon(true);
            return t;
        });
    }

    /** 异步派发，评估线程不被外部 HTTP/SMTP 阻塞。 */
    @Override
    public void accept(AlertEvent event) {
        executor.execute(() -> dispatch(event));
    }

    /** 分组批次异步派发，评估线程不被外部 HTTP/SMTP 阻塞。 */
    public void acceptGroup(List<AlertEvent> events, int headCount) {
        if (events == null || events.isEmpty()) {
            return;
        }
        List<AlertEvent> snapshot = List.copyOf(events);
        executor.execute(() -> dispatchGroup(snapshot, headCount));
    }

    /** 同步派发一组告警，供测试与需要确定性的调用方使用。 */
    public void dispatchGroup(List<AlertEvent> events) {
        dispatchGroup(events, 5);
    }

    /**
     * 按「订阅渠道集合」把一批事件分组发送：每个渠道只收到订阅它的那部分告警，
     * 避免规则 A 的告警串发到规则 B 的渠道（与 Go 版 flushGroup 一致）。
     */
    public void dispatchGroup(List<AlertEvent> events, int headCount) {
        if (events == null || events.isEmpty()) {
            return;
        }
        List<AlertEvent> applied = events.stream().map(this::applyPipeline).toList();
        LinkedHashMap<String, List<AlertEvent>> byChannels = new LinkedHashMap<>();
        for (AlertEvent event : applied) {
            List<String> selected = event.notifyChannels();
            if (selected == null || selected.isEmpty()) {
                continue;
            }
            List<String> sorted = new java.util.ArrayList<>(selected);
            java.util.Collections.sort(sorted);
            byChannels.computeIfAbsent(String.join("|", sorted), k -> new java.util.ArrayList<>())
                    .add(event);
        }
        NotifyConfig cfg = store.get();
        GroupingConfig groupingConfig = grouping == null ? null : grouping.get();
        boolean converge = groupingConfig != null && groupingConfig.convergeEnabled();
        int limit = groupingConfig != null ? groupingConfig.headCount() : headCount;
        for (Map.Entry<String, List<AlertEvent>> entry : byChannels.entrySet()) {
            List<AlertEvent> group = entry.getValue();
            for (String channel : entry.getKey().split("\\|")) {
                Exception error = null;
                try {
                    List<AlertEvent> out = group.stream().map(e -> forChannel(e, channel)).toList();
                    if (converge) {
                        // 收敛必须在模板渲染之后：摘要追加到头部描述，先收敛会被模板覆盖。
                        out = Converger.converge(out, limit, List.of());
                    }
                    switch (channel) {
                        case "email" -> {
                            if (cfg.email.enabled) {
                                sendGroupEmail(cfg.email, out, limit);
                            }
                        }
                        case "webhook" -> {
                            if (cfg.webhook.enabled) {
                                sendGroupWebhook(cfg.webhook, out);
                            }
                        }
                        case "dingtalk" -> {
                            if (cfg.dingtalk.enabled) {
                                sendGroupDingTalk(cfg.dingtalk, out, limit);
                            }
                        }
                        case "feishu" -> {
                            if (cfg.feishu.enabled) {
                                sendGroupFeishu(cfg.feishu, out, limit);
                            }
                        }
                        case "wecom" -> {
                            if (cfg.wecom.enabled) {
                                sendGroupWeCom(cfg.wecom, out, limit);
                            }
                        }
                        default -> LOG.warn("未知通知渠道: {}", channel);
                    }
                } catch (Exception e) {
                    error = e;
                    LOG.warn("分组通知发送失败: channel={}, count={}", channel, group.size(), e);
                }
                recordNotify(channel, error);
            }
        }
    }

    /** 同步派发，供测试与需要确定性的调用方使用。 */
    public void dispatch(AlertEvent event) {
        Exception error = dispatchChecked(event);
        if (error != null) {
            LOG.warn("通知发送失败: rule={}, event={}", event.ruleName(), event.id(), error);
        }
    }

    /**
     * 同步派发并返回首个失败原因；全部成功返回 null。
     * 手动测试告警据此把失败如实回传给调用方（与 Go 版 ok=false + error 一致）。
     */
    public Exception dispatchChecked(AlertEvent event) {
        List<String> channels = event.notifyChannels();
        if (channels == null || channels.isEmpty()) {
            return null;
        }
        NotifyConfig cfg = store.get();
        AlertEvent applied = applyPipeline(event);
        Exception first = null;
        for (String channel : channels) {
            Exception error = null;
            try {
                sendOne(cfg, channel, forChannel(applied, channel));
            } catch (Exception e) {
                error = e;
                LOG.warn("通知发送失败: channel={}, rule={}, event={}", channel,
                        event.ruleName(), event.id(), e);
                if (first == null) {
                    first = e;
                }
            }
            recordNotify(channel, error);
        }
        return first;
    }

    /** 按渠道名派发单条告警；渠道未启用或未知时跳过。 */
    private void sendOne(NotifyConfig cfg, String channel, AlertEvent out) throws Exception {
        switch (channel) {
            case "email" -> {
                if (cfg.email.enabled) {
                    sendEmail(cfg.email, out);
                }
            }
            case "webhook" -> {
                if (cfg.webhook.enabled) {
                    sendWebhook(cfg.webhook, out);
                }
            }
            case "dingtalk" -> {
                if (cfg.dingtalk.enabled) {
                    sendDingTalk(cfg.dingtalk, out);
                }
            }
            case "feishu" -> {
                if (cfg.feishu.enabled) {
                    sendFeishu(cfg.feishu, out);
                }
            }
            case "wecom" -> {
                if (cfg.wecom.enabled) {
                    sendWeCom(cfg.wecom, out);
                }
            }
            default -> LOG.warn("未知通知渠道: {}", channel);
        }
    }

    /** 发送一封测试邮件；邮件渠道未启用时抛出可直接展示给用户的错误。 */
    public void sendTestEmail() throws Exception {
        NotifyConfig cfg = store.get();
        if (!cfg.email.enabled) {
            throw new IllegalStateException("邮件渠道未启用或未配置（请先在「通知配置」中开启并保存）");
        }
        AlertEvent test = AlertEvent.builder()
                .id("test-" + System.currentTimeMillis())
                .ruleId("test-rule")
                .ruleName("测试邮件")
                .node("manual")
                .metric("test")
                .operator(">=")
                .severity("info")
                .state(AlertEvent.STATE_FIRING)
                .message("这是一封由用户手动触发的测试邮件，用于验证 SMTP 配置与链路")
                .startsAt(System.currentTimeMillis())
                .build();
        sendEmail(cfg.email, test);
    }

    /** 发送分组告警邮件。 */
    private void sendGroupEmail(NotifyConfig.Email cfg, List<AlertEvent> events,
                                int headCount) throws Exception {
        String subject = "[监控告警][分组] 共 " + events.size() + " 条";
        mail.send(cfg, subject, groupText(events, headCount));
    }

    /** 发送分组告警到全部 Webhook 地址（JSON 信封含 group/count/events）。 */
    private void sendGroupWebhook(NotifyConfig.Webhook cfg, List<AlertEvent> events) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("group", true);
        payload.put("count", events.size());
        payload.put("events", events);
        String body = JSON.writeValueAsString(payload);
        for (String url : cfg.urls) {
            postJson(url, body);
        }
    }

    /** 发送分组告警到钉钉机器人（markdown 消息，支持加签与 @手机号）。 */
    private void sendGroupDingTalk(NotifyConfig.DingTalk cfg, List<AlertEvent> events,
                                   int headCount) throws Exception {
        long ts = System.currentTimeMillis();
        String sign = cfg.secret == null || cfg.secret.isEmpty()
                ? "" : hmacBase64(cfg.secret, ts + "\n" + cfg.secret);
        Map<String, Object> markdown = new LinkedHashMap<>();
        markdown.put("title", "监控告警（分组）");
        markdown.put("text", groupText(events, headCount));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "markdown");
        payload.put("markdown", markdown);
        if (!cfg.atMobiles.isEmpty()) {
            payload.put("at", Map.of("atMobiles", cfg.atMobiles));
        }
        String body = JSON.writeValueAsString(payload);
        for (String base : cfg.urls) {
            String url = base;
            if (!sign.isEmpty()) {
                url = base + (base.contains("?") ? "&" : "?") + "timestamp=" + ts
                        + "&sign=" + URLEncoder.encode(sign, StandardCharsets.UTF_8);
            }
            postJson(url, body);
        }
    }

    /** 发送分组告警到飞书机器人（text 消息，支持签名校验）。 */
    private void sendGroupFeishu(NotifyConfig.Feishu cfg, List<AlertEvent> events,
                                 int headCount) throws Exception {
        long ts = System.currentTimeMillis() / 1000;
        String sign = cfg.secret == null || cfg.secret.isEmpty()
                ? "" : hmacBase64(cfg.secret, ts + "\n" + cfg.secret);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msg_type", "text");
        payload.put("content", Map.of("text", groupText(events, headCount)));
        if (!sign.isEmpty()) {
            payload.put("timestamp", String.valueOf(ts));
            payload.put("sign", sign);
        }
        String body = JSON.writeValueAsString(payload);
        for (String url : cfg.urls) {
            postJson(url, body);
        }
    }

    /** 发送分组告警到企业微信机器人（text 消息，支持 @成员）。 */
    private void sendGroupWeCom(NotifyConfig.WeCom cfg, List<AlertEvent> events,
                                int headCount) throws Exception {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("content", groupText(events, headCount));
        if (!cfg.mentionedList.isEmpty()) {
            content.put("mentioned_list", cfg.mentionedList);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "text");
        payload.put("content", content);
        String body = JSON.writeValueAsString(payload);
        for (String url : cfg.urls) {
            postJson(url, body);
        }
    }

    /** 生成分组告警纯文本：逐条列出前 headCount 条并带上描述（含收敛摘要），其余省略。 */
    private static String groupText(List<AlertEvent> events, int headCount) {
        int limit = headCount <= 0 ? 5 : Math.min(headCount, events.size());
        StringBuilder text = new StringBuilder("[监控告警] 分组告警，共 ")
                .append(events.size()).append(" 条\n");
        for (int i = 0; i < limit; i++) {
            AlertEvent e = events.get(i);
            text.append(i + 1).append(". [").append(severityLabel(String.valueOf(e.severity())))
                    .append("] ").append(e.ruleName()).append(" @").append(e.node())
                    .append(" ").append(time(e.startsAt())).append("\n");
            if (e.message() != null && !e.message().isEmpty()) {
                // 收敛摘要写在头部描述里；文本渠道必须带上描述，否则摘要不可见。
                text.append("   描述: ").append(e.message()).append("\n");
            }
        }
        if (events.size() > limit) {
            text.append("……其余 ").append(events.size() - limit).append(" 条略\n");
        }
        return text.toString();
    }

    /** 发送单条告警邮件。 */
    private void sendEmail(NotifyConfig.Email cfg, AlertEvent event) throws Exception {
        String subject = "[监控告警][" + severityLabel(event.severity()) + "] " + event.ruleName();
        String body = "告警事件\n"
                + "节点: " + event.node() + "\n"
                + "节点 IP: " + ipOrDash(event.nodeIp()) + "\n"
                + "规则: " + event.ruleName() + "\n"
                + "指标: " + event.metric() + "\n"
                + "触发值: " + number(event.value()) + " " + event.operator()
                + " 阈值 " + number(event.threshold()) + "\n"
                + "状态: " + stateLabel(event.state()) + "\n"
                + "时间: " + time(event.startsAt()) + "\n"
                + "描述: " + event.message() + "\n";
        mail.send(cfg, subject, body);
    }

    /** 把告警事件 JSON 推送到全部 Webhook 地址。 */
    private void sendWebhook(NotifyConfig.Webhook cfg, AlertEvent event) throws Exception {
        String payload = JSON.writeValueAsString(event);
        for (String url : cfg.urls) {
            postJson(url, payload);
        }
    }

    /** 发送单条告警到钉钉机器人（markdown 消息）。 */
    private void sendDingTalk(NotifyConfig.DingTalk cfg, AlertEvent event) throws Exception {
        long ts = System.currentTimeMillis();
        String sign = cfg.secret == null || cfg.secret.isEmpty()
                ? "" : hmacBase64(cfg.secret, ts + "\n" + cfg.secret);
        Map<String, Object> markdown = new LinkedHashMap<>();
        markdown.put("title", "监控告警");
        markdown.put("text", alertMarkdown(event));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "markdown");
        payload.put("markdown", markdown);
        if (!cfg.atMobiles.isEmpty()) {
            payload.put("at", Map.of("atMobiles", cfg.atMobiles));
        }
        for (String base : cfg.urls) {
            String url = base;
            if (!sign.isEmpty()) {
                url = base + (base.contains("?") ? "&" : "?") + "timestamp=" + ts
                        + "&sign=" + URLEncoder.encode(sign, StandardCharsets.UTF_8);
            }
            postJson(url, JSON.writeValueAsString(payload));
        }
    }

    /** 发送单条告警到飞书机器人（text 消息）。 */
    private void sendFeishu(NotifyConfig.Feishu cfg, AlertEvent event) throws Exception {
        long ts = System.currentTimeMillis() / 1000;
        String sign = cfg.secret == null || cfg.secret.isEmpty()
                ? "" : hmacBase64(cfg.secret, ts + "\n" + cfg.secret);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msg_type", "text");
        payload.put("content", Map.of("text", alertText(event)));
        if (!sign.isEmpty()) {
            payload.put("timestamp", String.valueOf(ts));
            payload.put("sign", sign);
        }
        String body = JSON.writeValueAsString(payload);
        for (String url : cfg.urls) {
            postJson(url, body);
        }
    }

    /** 发送单条告警到企业微信机器人（text 消息）。 */
    private void sendWeCom(NotifyConfig.WeCom cfg, AlertEvent event) throws Exception {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("content", alertText(event));
        if (!cfg.mentionedList.isEmpty()) {
            content.put("mentioned_list", cfg.mentionedList);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "text");
        payload.put("content", content);
        String body = JSON.writeValueAsString(payload);
        for (String url : cfg.urls) {
            postJson(url, body);
        }
    }

    /** POST JSON 并检查 HTTP 状态与机器人业务码（errcode/code）。 */
    private void postJson(String url, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() >= 300) {
            throw new IllegalStateException("通知渠道返回 " + response.statusCode());
        }
        String responseBody = response.body();
        if (responseBody == null || responseBody.isBlank()) {
            return;
        }
        try {
            JsonNode node = JSON.readTree(responseBody);
            JsonNode errcode = node.get("errcode");
            if (errcode != null && errcode.asInt() != 0) {
                throw new IllegalStateException("通知渠道业务错误 errcode=" + errcode.asInt());
            }
            JsonNode code = node.get("code");
            if (code != null && code.asInt() != 0) {
                throw new IllegalStateException("通知渠道业务错误 code=" + code.asInt());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 自定义 Webhook 网关常返回非 JSON；按 Go 版语义视为成功。
        }
    }

    /** 用 HmacSHA256 计算签名并 Base64 编码。 */
    private static String hmacBase64(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    /** 生成单条告警纯文本（飞书/企业微信使用）。 */
    private static String alertText(AlertEvent e) {
        return "[监控告警] 级别:" + e.severity() + " 状态:" + e.state() + "\n"
                + "节点: " + e.node() + "\n"
                + "规则: " + e.ruleName() + "\n"
                + "指标: " + e.metric() + "\n"
                + "触发值: " + number(e.value()) + " " + e.operator()
                + " 阈值 " + number(e.threshold()) + "\n"
                + "时间: " + time(e.startsAt()) + "\n"
                + "描述: " + e.message();
    }

    /** 生成单条告警 Markdown 文本（钉钉使用）。 */
    private static String alertMarkdown(AlertEvent e) {
        return "### 监控告警\n"
                + "> **级别**: " + e.severity() + "  **状态**: " + e.state() + "\n"
                + "> **节点**: " + e.node() + "\n"
                + "> **规则**: " + e.ruleName() + "\n"
                + "> **指标**: " + e.metric() + "\n"
                + "> **触发值**: " + number(e.value()) + " " + e.operator()
                + " 阈值 " + number(e.threshold()) + "\n"
                + "> **时间**: " + time(e.startsAt()) + "\n"
                + "> **描述**: " + e.message();
    }

    /** 告警级别中文标签，未知级别原样返回。 */
    private static String severityLabel(String severity) {
        return switch (severity) {
            case "critical" -> "紧急";
            case "warning" -> "警告";
            case "info" -> "信息";
            default -> severity;
        };
    }

    /** 告警状态中文标签。 */
    private static String stateLabel(String state) {
        return switch (state) {
            case AlertEvent.STATE_FIRING -> "告警中";
            case AlertEvent.STATE_RESOLVED -> "已恢复";
            default -> state;
        };
    }

    /** 空 IP 显示为短横线。 */
    private static String ipOrDash(String ip) {
        return ip == null || ip.isEmpty() ? "-" : ip;
    }

    /** 数值格式化为两位小数（固定 Locale 避免千分位差异）。 */
    private static String number(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /** 毫秒时间戳格式化为可读时间，0 返回空字符串。 */
    private static String time(long millis) {
        return millis == 0 ? "" : TIME.format(Instant.ofEpochMilli(millis));
    }
}
