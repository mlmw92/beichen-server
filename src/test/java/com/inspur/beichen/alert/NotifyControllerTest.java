package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 通知配置接口：读取脱敏、保存沿用敏感字段、测试邮件返回可诊断结果。 */
class NotifyControllerTest {

    private NotifyStore store;
    private NotifyController controller;
    private final List<String> mail = new ArrayList<>();

    @BeforeEach
    void setUp() {
        store = new NotifyStore(new ConfigDocumentStore(TestDb.newJdbc()), new byte[32]);
        Notifier notifier = new Notifier(store, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                (cfg, subject, body) -> mail.add(subject + "\n" + body), Runnable::run);
        controller = new NotifyController(store, notifier);
    }

    @Test
    void getMasksSensitiveFields() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.password = "mail-pass-1";
        cfg.dingtalk.secret = "ding-sign-1";
        cfg.feishu.secret = "feishu-sign";
        store.save(cfg, "ops1");

        NotifyConfig got = controller.get();
        assertEquals("", got.email.password);
        assertEquals("", got.dingtalk.secret);
        assertEquals("", got.feishu.secret);
    }

    @Test
    void putSavesAndPreservesBlankSensitiveFields() {
        NotifyConfig first = new NotifyConfig();
        first.email.password = "mail-pass-1";
        first.dingtalk.secret = "ding-sign-1";
        first.feishu.secret = "feishu-sign";
        store.save(first, "ops1");

        NotifyConfig incoming = new NotifyConfig();
        incoming.email.smtpHost = "smtp.example.com";
        incoming.email.password = "";
        incoming.dingtalk.secret = "";
        incoming.feishu.secret = "";
        Map<String, String> response = controller.put(incoming, null);

        assertEquals("已保存并生效", response.get("message"));
        NotifyConfig saved = store.get();
        assertEquals("smtp.example.com", saved.email.smtpHost);
        assertEquals("mail-pass-1", saved.email.password);
        assertEquals("ding-sign-1", saved.dingtalk.secret);
        assertEquals("feishu-sign", saved.feishu.secret);
    }

    @Test
    void testEndpointReturnsSuccessAndMailDetails() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.enabled = true;
        cfg.email.from = "monitor@example.com";
        cfg.email.to = List.of("ops@example.com");
        store.save(cfg, "ops1");

        Map<String, Object> result = controller.test();
        assertEquals(true, result.get("ok"));
        assertTrue(String.valueOf(result.get("message")).contains("测试邮件发送成功"));
        assertEquals(1, mail.size());
        assertTrue(mail.get(0).contains("测试邮件"));
    }

    @Test
    void testEndpointReturnsErrorWhenEmailDisabled() {
        Map<String, Object> result = controller.test();
        assertEquals(false, result.get("ok"));
        assertTrue(String.valueOf(result.get("error")).contains("未启用"));
    }
}
