package com.inspur.beichen.alert;

/** 邮件发送接缝：生产实现走 SMTP，测试可注入内存实现。 */
public interface MailTransport {

    /** 按邮件配置发送一封纯文本邮件。 */
    void send(NotifyConfig.Email config, String subject, String body) throws Exception;
}
