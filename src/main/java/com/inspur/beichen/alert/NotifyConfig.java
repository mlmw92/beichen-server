package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.List;

/**
 * 通知渠道配置，字段与 Go 版 {@code config.NotifyConfig} 对应。
 *
 * <p>YAML 文档与 Go 版共用命名空间 {@code notify}，字段名保持 camelCase
 * （Go 的 yaml tag 即 camelCase），因此两版可以互相读写。</p>
 */
public class NotifyConfig {

    /** 邮件通知配置。 */
    public Email email = new Email();
    /** Webhook 通知配置。 */
    public Webhook webhook = new Webhook();
    /** 钉钉机器人通知配置。 */
    public DingTalk dingtalk = new DingTalk();
    /** 飞书机器人通知配置。 */
    public Feishu feishu = new Feishu();
    /** 企业微信机器人通知配置。 */
    public WeCom wecom = new WeCom();

    /** 邮件渠道配置。 */
    public static class Email {
        /** 是否启用邮件通知。 */
        public boolean enabled;
        /** SMTP 服务器地址。 */
        public String smtpHost = "";
        /** SMTP 端口，默认 587。 */
        public int smtpPort = 587;
        /** SMTP 登录用户名。 */
        public String username = "";
        /** SMTP 登录密码（脱敏视图不返回）。 */
        public String password = "";
        /** 发件人地址。 */
        public String from = "";
        /** 收件人地址列表。 */
        public List<String> to = new ArrayList<>();
        /** 是否使用隐式 TLS（SMTPS）。 */
        public boolean useTLS;
        /** 是否使用 STARTTLS 升级明文连接，默认开启。 */
        public boolean useStartTLS = true;
    }

    /** 通用 Webhook 渠道配置。 */
    public static class Webhook {
        /** 是否启用 Webhook 通知。 */
        public boolean enabled;
        /** 接收通知的 Webhook 地址列表。 */
        public List<String> urls = new ArrayList<>();
    }

    /** 钉钉机器人渠道配置。 */
    public static class DingTalk {
        /** 是否启用钉钉通知。 */
        public boolean enabled;
        /** 机器人 Webhook 地址列表。 */
        public List<String> urls = new ArrayList<>();
        /** 加签密钥（脱敏视图不返回）。 */
        public String secret = "";
        /** @ 指定手机号的列表。 */
        public List<String> atMobiles = new ArrayList<>();
    }

    /** 飞书机器人渠道配置。 */
    public static class Feishu {
        /** 是否启用飞书通知。 */
        public boolean enabled;
        /** 机器人 Webhook 地址列表。 */
        public List<String> urls = new ArrayList<>();
        /** 签名校验密钥（脱敏视图不返回）。 */
        public String secret = "";
    }

    /** 企业微信机器人渠道配置。 */
    public static class WeCom {
        /** 是否启用企业微信通知。 */
        public boolean enabled;
        /** 机器人 Webhook 地址列表。 */
        public List<String> urls = new ArrayList<>();
        /** @ 指定成员的列表。 */
        public List<String> mentionedList = new ArrayList<>();
    }

    /** 补齐零值默认并消除 null 集合，避免保存后再读取时出现 NPE。 */
    public void normalize() {
        if (email == null) {
            email = new Email();
        }
        if (webhook == null) {
            webhook = new Webhook();
        }
        if (dingtalk == null) {
            dingtalk = new DingTalk();
        }
        if (feishu == null) {
            feishu = new Feishu();
        }
        if (wecom == null) {
            wecom = new WeCom();
        }
        if (email.smtpPort <= 0) {
            email.smtpPort = 587;
        }
        email.smtpHost = nz(email.smtpHost);
        email.username = nz(email.username);
        email.password = nz(email.password);
        email.from = nz(email.from);
        email.to = nzList(email.to);
        webhook.urls = nzList(webhook.urls);
        dingtalk.urls = nzList(dingtalk.urls);
        dingtalk.secret = nz(dingtalk.secret);
        dingtalk.atMobiles = nzList(dingtalk.atMobiles);
        feishu.urls = nzList(feishu.urls);
        feishu.secret = nz(feishu.secret);
        wecom.urls = nzList(wecom.urls);
        wecom.mentionedList = nzList(wecom.mentionedList);
    }

    /** 深拷贝，避免调用方修改缓存中的配置。 */
    public NotifyConfig copy() {
        NotifyConfig c = new NotifyConfig();
        c.email.enabled = email.enabled;
        c.email.smtpHost = email.smtpHost;
        c.email.smtpPort = email.smtpPort;
        c.email.username = email.username;
        c.email.password = email.password;
        c.email.from = email.from;
        c.email.to = new ArrayList<>(email.to == null ? List.of() : email.to);
        c.email.useTLS = email.useTLS;
        c.email.useStartTLS = email.useStartTLS;
        c.webhook.enabled = webhook.enabled;
        c.webhook.urls = new ArrayList<>(webhook.urls == null ? List.of() : webhook.urls);
        c.dingtalk.enabled = dingtalk.enabled;
        c.dingtalk.urls = new ArrayList<>(dingtalk.urls == null ? List.of() : dingtalk.urls);
        c.dingtalk.secret = dingtalk.secret;
        c.dingtalk.atMobiles = new ArrayList<>(
                dingtalk.atMobiles == null ? List.of() : dingtalk.atMobiles);
        c.feishu.enabled = feishu.enabled;
        c.feishu.urls = new ArrayList<>(feishu.urls == null ? List.of() : feishu.urls);
        c.feishu.secret = feishu.secret;
        c.wecom.enabled = wecom.enabled;
        c.wecom.urls = new ArrayList<>(wecom.urls == null ? List.of() : wecom.urls);
        c.wecom.mentionedList = new ArrayList<>(
                wecom.mentionedList == null ? List.of() : wecom.mentionedList);
        return c;
    }

    /** 脱敏视图：不回显邮件密码与机器人加签密钥。 */
    public NotifyConfig masked() {
        NotifyConfig c = copy();
        c.email.password = "";
        c.dingtalk.secret = "";
        c.feishu.secret = "";
        return c;
    }

    /** null 转空字符串。 */
    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** null 转空列表，并返回副本避免共享可变集合。 */
    private static List<String> nzList(List<String> value) {
        return value == null ? new ArrayList<>() : new ArrayList<>(value);
    }
}
