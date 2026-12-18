package com.inspur.beichen.ai;

/**
 * OpenAI 兼容对话消息。
 *
 * @param role    角色（system/user/assistant）
 * @param content 消息内容
 */
public record ChatMessage(String role, String content) {
    /** 规范化空值，避免序列化出 null。 */
    public ChatMessage {
        role = role == null ? "" : role;
        content = content == null ? "" : content;
    }
}
