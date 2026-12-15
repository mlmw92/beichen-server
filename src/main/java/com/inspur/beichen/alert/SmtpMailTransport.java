package com.inspur.beichen.alert;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * SMTP 邮件发送。TLS 语义与 Go 版一致：
 * {@code useStartTLS}（或 587 端口的 {@code useTLS}）走 STARTTLS，其余 {@code useTLS} 走隐式 TLS。
 */
public class SmtpMailTransport implements MailTransport {

    /** 连接/读写超时（毫秒）。 */
    private static final int TIMEOUT_MS = 10_000;

    /** 按配置发送纯文本邮件；未启用或无收件人时直接跳过。 */
    @Override
    public void send(NotifyConfig.Email cfg, String subject, String body) throws Exception {
        if (!cfg.enabled) {
            return;
        }
        if (cfg.to == null || cfg.to.isEmpty()) {
            return;
        }
        boolean startTls = cfg.useStartTLS || (cfg.useTLS && cfg.smtpPort == 587);
        boolean implicitTls = cfg.useTLS && !startTls;

        Properties props = new Properties();
        props.put("mail.smtp.host", cfg.smtpHost);
        props.put("mail.smtp.port", String.valueOf(cfg.smtpPort));
        props.put("mail.smtp.connectiontimeout", String.valueOf(TIMEOUT_MS));
        props.put("mail.smtp.timeout", String.valueOf(TIMEOUT_MS));
        props.put("mail.smtp.writetimeout", String.valueOf(TIMEOUT_MS));
        if (cfg.username != null && !cfg.username.isEmpty()) {
            props.put("mail.smtp.auth", "true");
        }
        if (startTls) {
            props.put("mail.smtp.starttls.enable", "true");
        }
        if (implicitTls) {
            props.put("mail.smtp.ssl.enable", "true");
        }

        Session session;
        if (cfg.username != null && !cfg.username.isEmpty()) {
            session = Session.getInstance(props, new Authenticator() {
                /** 返回 SMTP 认证所需的用户名与密码。 */
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(cfg.username, cfg.password);
                }
            });
        } else {
            session = Session.getInstance(props);
        }

        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(cfg.from));
        for (String to : cfg.to) {
            message.addRecipient(Message.RecipientType.TO, new InternetAddress(to));
        }
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setText(body, StandardCharsets.UTF_8.name());
        Transport.send(message);
    }
}
