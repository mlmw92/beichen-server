package com.inspur.beichen.container;

/** K8s 直连查询/写操作失败（配置缺失、apiserver 非 2xx、响应解析失败等）。 */
public class K8sProxyException extends RuntimeException {
    public K8sProxyException(String message) {
        super(message);
    }

    public K8sProxyException(String message, Throwable cause) {
        super(message, cause);
    }
}
