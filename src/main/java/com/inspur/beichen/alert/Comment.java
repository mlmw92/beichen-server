package com.inspur.beichen.alert;

/**
 * 告警处置过程中的一条协作评论。
 *
 * @param user 评论人
 * @param text 评论内容
 * @param time 评论时间戳
 */
public record Comment(String user, String text, long time) {
}
