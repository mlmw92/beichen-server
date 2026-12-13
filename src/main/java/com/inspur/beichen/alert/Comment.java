package com.inspur.beichen.alert;

/** 告警处置过程中的一条协作评论。 */
public record Comment(String user, String text, long time) {
}
