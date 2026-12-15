package com.inspur.beichen.container;

/** K8s 直连查询/写操作失败（配置缺失、apiserver 非 2xx、响应解析失败等）。 */
public class K8sProxyException extends RuntimeException {
    /** 使用错误信息构造异常。 */
    public K8sProxyException(String message) {
        super(message);
    }

    /** 使用错误信息与根因构造异常。 */
    public K8sProxyException(String message, Throwable cause) {
        super(message, cause);
    }
}
