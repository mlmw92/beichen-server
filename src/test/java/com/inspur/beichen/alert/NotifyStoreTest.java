package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 通知配置存储：默认值、与 Go 同命名空间的加解密往返、敏感字段留空沿用旧值。 */
class NotifyStoreTest {

    private JdbcTemplate jdbc;
    private ConfigDocumentStore documents;
    private NotifyStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        documents = new ConfigDocumentStore(jdbc);
        store = new NotifyStore(documents, new byte[32]);
    }

    @Test
    void missingDocumentUsesDisabledDefaults() {
        NotifyConfig cfg = store.get();
        assertFalse(cfg.email.enabled);
        assertFalse(cfg.webhook.enabled);
        assertEquals(587, cfg.email.smtpPort);
        assertTrue(cfg.email.useStartTLS);
        assertNotNull(cfg.email.to);
        assertNotNull(cfg.webhook.urls);
    }

    @Test
    void saveAndReloadRoundTripsAllChannels() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.enabled = true;
        cfg.email.smtpHost = "smtp.example.com";
        cfg.email.smtpPort = 465;
        cfg.email.username = "monitor";
        cfg.email.password = "secret";
        cfg.email.from = "monitor@example.com";
        cfg.email.to = List.of("ops@example.com");
        cfg.email.useTLS = true;
        cfg.webhook.enabled = true;
        cfg.webhook.urls = List.of("https://example.com/hook");
        cfg.dingtalk.enabled = true;
        cfg.dingtalk.urls = List.of("https://oapi.dingtalk.com/robot/send?access_token=t");
        cfg.dingtalk.secret = "ding-sign-key";
        cfg.dingtalk.atMobiles = List.of("13800000000");
        cfg.feishu.enabled = true;
        cfg.feishu.urls = List.of("https://open.feishu.cn/hook");
        cfg.feishu.secret = "feishu-sign-key";
        cfg.wecom.enabled = true;
        cfg.wecom.urls = List.of("https://qyapi.weixin.qq.com/hook");
        cfg.wecom.mentionedList = List.of("@all");
        store.save(cfg, "ops1");

        NotifyStore reloaded = new NotifyStore(documents, new byte[32]);
        NotifyConfig got = reloaded.get();
        assertTrue(got.email.enabled);
        assertEquals("smtp.example.com", got.email.smtpHost);
        assertEquals(465, got.email.smtpPort);
        assertEquals("secret", got.email.password);
        assertEquals(List.of("ops@example.com"), got.email.to);
        assertTrue(got.email.useTLS);
        assertEquals(List.of("https://example.com/hook"), got.webhook.urls);
        assertEquals("ding-sign-key", got.dingtalk.secret);
        assertEquals(List.of("13800000000"), got.dingtalk.atMobiles);
        assertEquals("feishu-sign-key", got.feishu.secret);
        assertEquals(List.of("@all"), got.wecom.mentionedList);
    }

    @Test
    void blankSensitiveFieldsKeepPreviousValues() {
        NotifyConfig first = new NotifyConfig();
        first.email.password = "old-mail";
        first.dingtalk.secret = "old-ding";
        first.feishu.secret = "old-feishu";
        store.save(first, "ops1");

        NotifyConfig second = new NotifyConfig();
        second.email.smtpHost = "smtp2.example.com";
        second.email.password = "";
        second.dingtalk.secret = "   ";
        second.feishu.secret = null;
        store.save(second, "ops1");

        NotifyConfig got = store.get();
        assertEquals("old-mail", got.email.password);
        assertEquals("old-ding", got.dingtalk.secret);
        assertEquals("old-feishu", got.feishu.secret);
        assertEquals("smtp2.example.com", got.email.smtpHost);
    }

    @Test
    void nonBlankSensitiveFieldsReplacePreviousValues() {
        NotifyConfig first = new NotifyConfig();
        first.email.password = "old";
        first.dingtalk.secret = "old";
        first.feishu.secret = "old";
        store.save(first, "ops1");

        NotifyConfig second = new NotifyConfig();
        second.email.password = "new-mail";
        second.dingtalk.secret = "new-ding";
        second.feishu.secret = "new-feishu";
        store.save(second, "ops1");

        NotifyConfig got = store.get();
        assertEquals("new-mail", got.email.password);
        assertEquals("new-ding", got.dingtalk.secret);
        assertEquals("new-feishu", got.feishu.secret);
    }

    @Test
    void persistedDocumentIsEncryptedWithMasterKey() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.password = "plain-text-password";
        store.save(cfg, "ops1");

        String payload = jdbc.queryForObject(
                "SELECT payload FROM config_documents WHERE namespace = ?", String.class,
                NotifyStore.NAMESPACE);
        assertNotNull(payload);
        assertTrue(payload.contains("\"encoding\":\"aes-gcm\""), payload);
        assertFalse(payload.contains("plain-text-password"), payload);
    }

    @Test
    void returnedConfigIsDefensiveCopy() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.smtpHost = "original";
        store.save(cfg, "ops1");

        NotifyConfig got = store.get();
        got.email.smtpHost = "mutated";
        assertEquals("original", store.get().email.smtpHost);
    }

    @Test
    void normalizeFillsNullListsAndPort() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.smtpPort = 0;
        cfg.email.to = null;
        cfg.webhook.urls = null;
        cfg.dingtalk.urls = null;
        cfg.dingtalk.atMobiles = null;
        cfg.feishu.urls = null;
        cfg.wecom.urls = null;
        cfg.wecom.mentionedList = null;
        cfg.normalize();

        assertEquals(587, cfg.email.smtpPort);
        assertEquals(List.of(), cfg.email.to);
        assertEquals(List.of(), cfg.webhook.urls);
        assertEquals(List.of(), cfg.dingtalk.urls);
        assertEquals(List.of(), cfg.dingtalk.atMobiles);
        assertEquals(List.of(), cfg.feishu.urls);
        assertEquals(List.of(), cfg.wecom.urls);
        assertEquals(List.of(), cfg.wecom.mentionedList);
    }

    @Test
    void documentFormatIsCamelCaseYamlCompatibleWithGo() {
        NotifyConfig cfg = new NotifyConfig();
        cfg.email.smtpHost = "smtp.example.com";
        cfg.email.useStartTLS = true;
        store.save(cfg, "ops1");

        // 读取原始密文不现实；用同密钥的 persister 解密后检查 YAML 字段名。
        byte[] raw = new ConfigDocumentPersister(documents, NotifyStore.NAMESPACE,
                new byte[32], "yaml").load();
        String yaml = new String(raw, StandardCharsets.UTF_8);
        assertTrue(yaml.contains("smtpHost: smtp.example.com"), yaml);
        assertTrue(yaml.contains("useStartTLS: true"), yaml);
    }
}
