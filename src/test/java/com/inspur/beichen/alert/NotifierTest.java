package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.selfmon.SelfMonitor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 通知派发：按规则渠道发送、各渠道报文格式、禁用/未选渠道跳过、测试邮件。 */
class NotifierTest {

    private HttpServer server;
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private NotifyStore store;

    @BeforeEach
    void setUp() throws IOException {
        store = new NotifyStore(new ConfigDocumentStore(TestDb.newJdbc()), new byte[32]);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            queries.add(exchange.getRequestURI().getRawQuery());
            byte[] raw = exchange.getRequestBody().readAllBytes();
            bodies.add(new String(raw, StandardCharsets.UTF_8));
            byte[] ok = "{\"errcode\":0,\"code\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private Notifier notifier(MailTransport mail) {
        return new Notifier(store, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), mail, Runnable::run);
    }

    private static AlertEvent event(List<String> channels) {
        return event("n1", channels);
    }

    private static AlertEvent event(String node, List<String> channels) {
        return AlertEvent.builder().id("e1-" + node).ruleId("r1").ruleName("CPU 高").node(node)
                .instance("i1").metric("cpu_usage").value(95).operator(">").threshold(90)
                .severity("warning").state("firing").message("cpu_usage 95.00 > 阈值 90.00")
                .startsAt(1_700_000_000_000L).notify(channels).build();
    }

    @Test
    void webhookReceivesEventJsonOnlyWhenSelected() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatch(event(List.of("webhook")));

        assertEquals(List.of("/hook"), paths);
        String body = bodies.get(0);
        assertTrue(body.contains("\"ruleName\":\"CPU 高\""), body);
        assertTrue(body.contains("\"state\":\"firing\""), body);
        assertTrue(body.contains("\"notify\":[\"webhook\"]"), body);
    }

    @Test
    void webhookReceivesGroupedBatch() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatchGroup(List.of(event("n1", List.of("webhook")),
                event("n2", List.of("webhook"))));

        assertEquals(1, paths.size());
        String body = bodies.get(0);
        assertTrue(body.contains("\"group\":true"), body);
        assertTrue(body.contains("\"count\":2"), body);
        assertTrue(body.contains("\"events\""), body);
        assertTrue(body.contains("n1"), body);
        assertTrue(body.contains("n2"), body);
    }

    @Test
    void groupedBatchOnlyGoesToChannelsSubscribedByItsEvents() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        cfg.wecom.enabled = true;
        cfg.wecom.urls = List.of(url("/wecom"));
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatchGroup(List.of(event("n1", List.of("webhook")),
                event("n2", List.of("wecom"))));

        assertEquals(2, paths.size(), "每个渠道只收到订阅它的那部分告警");
        String webhook = bodies.get(paths.indexOf("/hook"));
        String wecom = bodies.get(paths.indexOf("/wecom"));
        assertTrue(webhook.contains("\"node\":\"n1\"") && !webhook.contains("\"node\":\"n2\""), webhook);
        assertTrue(wecom.contains("@n2") && !wecom.contains("@n1"), wecom);
    }

    @Test
    void convergeMergesBatchIntoHeadWithSummary() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        store.save(cfg, "ops1");

        GroupingStore grouping = new GroupingStore(new ConfigDocumentStore(TestDb.newJdbc()));
        GroupingConfig gc = new GroupingConfig();
        gc.enabled = true;
        gc.converge = true;
        gc.headCount = 2;
        grouping.save(gc);

        Notifier n = notifier((c, s, b) -> {
        });
        n.setGroupingStore(grouping);

        AlertEvent critical = event("n3", List.of("webhook")).toBuilder()
                .severity("critical").ruleName("磁盘满").build();
        n.dispatchGroup(List.of(event("n1", List.of("webhook")),
                event("n2", List.of("webhook")), critical));

        assertEquals(1, paths.size());
        String body = bodies.get(0);
        assertTrue(body.contains("\"group\":true"), body);
        assertTrue(body.contains("\"count\":1"), body);
        assertTrue(body.contains("磁盘满"), body);
        assertTrue(body.contains("【告警收敛】共 3 条告警合并为 1 条"), body);
        assertTrue(body.contains("Top 2"), body);
    }

    @Test
    void pipelineRelabelsAndRendersChannelMessage() {
        NotifyConfig notify = new NotifyConfig();
        notify.dingtalk.enabled = true;
        notify.dingtalk.urls = List.of(url("/ding"));
        store.save(notify, "ops1");

        PipelineConfig pipelineConfig = new PipelineConfig();
        EnrichRule enrich = new EnrichRule();
        enrich.target = "team";
        enrich.value = "ops";
        pipelineConfig.enrich.add(enrich);
        TemplateRule template = new TemplateRule();
        template.name = "钉钉精简版";
        template.channel = "dingtalk";
        template.template = "自定义 {{.RuleName}} @{{index .Labels \"team\"}}";
        pipelineConfig.templates.add(template);
        PipelineStore pipeline = new PipelineStore(new ConfigDocumentStore(TestDb.newJdbc()));
        pipeline.save(pipelineConfig);

        Notifier n = notifier((c, s, b) -> {
        });
        n.setPipelineStore(pipeline);
        n.dispatch(event(List.of("dingtalk")));

        assertEquals(List.of("/ding"), paths);
        assertTrue(bodies.get(0).contains("自定义 CPU 高 @ops"), bodies.get(0));
    }

    @Test
    void groupTextSummarizesEventsForTextChannels() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.wecom.enabled = true;
        cfg.wecom.urls = List.of(url("/wecom"));
        cfg.wecom.mentionedList = List.of("@all");
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatchGroup(List.of(event("n1", List.of("wecom")),
                event("n2", List.of("wecom"))));

        assertEquals(List.of("/wecom"), paths);
        String body = bodies.get(0);
        assertTrue(body.contains("分组告警"), body);
        assertTrue(body.contains("共 2 条"), body);
        assertTrue(body.contains("n1"), body);
        assertTrue(body.contains("n2"), body);
        assertTrue(body.contains("@all"), body);
    }

    @Test
    void disabledOrUnselectedChannelsAreSkipped() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = false;
        cfg.webhook.urls = List.of(url("/hook"));
        cfg.dingtalk.enabled = true;
        cfg.dingtalk.urls = List.of(url("/ding"));
        store.save(cfg, "ops1");

        Notifier n = notifier((c, s, b) -> {
        });
        n.dispatch(event(List.of("webhook")));
        n.dispatch(event(List.of()));

        assertEquals(List.of(), paths);
    }

    @Test
    void dingTalkSendsMarkdownAndSignature() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.dingtalk.enabled = true;
        cfg.dingtalk.urls = List.of(url("/ding?access_token=t"));
        cfg.dingtalk.secret = "ding-key";
        cfg.dingtalk.atMobiles = List.of("13800000000");
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatch(event(List.of("dingtalk")));

        assertEquals(List.of("/ding"), paths);
        assertNotNull(queries.get(0));
        assertTrue(queries.get(0).contains("timestamp="), queries.get(0));
        assertTrue(queries.get(0).contains("sign="), queries.get(0));
        String body = bodies.get(0);
        assertTrue(body.contains("\"msgtype\":\"markdown\""), body);
        assertTrue(body.contains("CPU 高"), body);
        assertTrue(body.contains("13800000000"), body);
    }

    @Test
    void feishuAndWeComUseTextPayloads() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.feishu.enabled = true;
        cfg.feishu.urls = List.of(url("/feishu"));
        cfg.feishu.secret = "feishu-key";
        cfg.wecom.enabled = true;
        cfg.wecom.urls = List.of(url("/wecom"));
        cfg.wecom.mentionedList = List.of("@all");
        store.save(cfg, "ops1");

        notifier((c, s, b) -> {
        }).dispatch(event(List.of("feishu", "wecom")));

        assertEquals(2, paths.size());
        String feishu = bodies.get(paths.indexOf("/feishu"));
        assertTrue(feishu.contains("\"msg_type\":\"text\""), feishu);
        assertTrue(feishu.contains("\"timestamp\""), feishu);
        String wecom = bodies.get(paths.indexOf("/wecom"));
        assertTrue(wecom.contains("\"msgtype\":\"text\""), wecom);
        assertTrue(wecom.contains("\"mentioned_list\":[\"@all\"]"), wecom);
    }

    @Test
    void emailTestUsesConfiguredRecipients() throws Exception {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.enabled = true;
        cfg.email.from = "monitor@example.com";
        cfg.email.to = List.of("ops@example.com");
        store.save(cfg, "ops1");

        List<String> sent = new ArrayList<>();
        notifier((c, subject, body) -> sent.add(c.from + "|" + c.to + "|" + subject + "|" + body))
                .sendTestEmail();

        assertEquals(1, sent.size());
        String message = sent.get(0);
        assertTrue(message.startsWith("monitor@example.com|[ops@example.com]|"), message);
        assertTrue(message.contains("测试邮件"), message);
        assertTrue(message.contains("SMTP"), message);
    }

    @Test
    void emailTestFailsWhenChannelDisabled() {
        Notifier n = notifier((c, s, b) -> {
        });
        IllegalStateException e = assertThrows(IllegalStateException.class, n::sendTestEmail);
        assertTrue(e.getMessage().contains("未启用"), e.getMessage());
    }

    @Test
    void acceptDispatchesThroughExecutor() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        store.save(cfg, "ops1");

        AtomicInteger runs = new AtomicInteger();
        Notifier n = new Notifier(store, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), (c, s, b) -> {
        }, r -> {
            runs.incrementAndGet();
            r.run();
        });
        n.accept(event(List.of("webhook")));

        assertEquals(1, runs.get());
        assertEquals(List.of("/hook"), paths);
    }

    @Test
    void recordsNotifyMetricsPerChannel() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of(url("/hook"));
        cfg.email.enabled = true;
        cfg.email.from = "monitor@example.com";
        cfg.email.to = List.of("ops@example.com");
        store.save(cfg, "ops1");

        SelfMonitor monitor = new SelfMonitor("v", "n", System::currentTimeMillis);
        Notifier n = new Notifier(store, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                (c, s, b) -> {
                    throw new IOException("smtp down");
                }, Runnable::run);
        n.setMonitor(monitor);

        n.dispatch(event(List.of("webhook", "email")));

        SelfMonitor.Snapshot s = monitor.snapshot();
        assertEquals(1, s.notify.byChannel.get("webhook").sent);
        assertEquals(0, s.notify.byChannel.get("webhook").failed);
        assertEquals(0, s.notify.byChannel.get("email").sent);
        assertEquals(1, s.notify.byChannel.get("email").failed);
        assertEquals(1, s.notify.sent);
        assertEquals(1, s.notify.failed);
    }
}
