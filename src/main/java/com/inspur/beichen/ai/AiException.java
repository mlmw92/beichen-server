package com.inspur.beichen.ai;

/** AI 上游调用异常：携带面向操作者的中文原因，不包含 API Key 等敏感信息。 */
public class AiException extends RuntimeException {
    /** 以可读原因构造异常。 */
    public AiException(String message) {
        super(message);
    }

    /** 以可读原因与底层异常构造异常。 */
    public AiException(String message, Throwable cause) {
        super(message, cause);
    }
}
