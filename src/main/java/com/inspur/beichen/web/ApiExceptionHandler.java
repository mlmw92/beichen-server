package com.inspur.beichen.web;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** 把业务异常映射为与英招一致的 4xx，而不是一律 500。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** 权限或安全校验失败映射为 403。 */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<?> forbidden(SecurityException e) {
        return ResponseEntity.status(403).body(Map.of("error", e.getMessage() == null ? "无权限" : e.getMessage()));
    }

    /** 参数或业务输入非法映射为 400。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage() == null ? "请求不合法" : e.getMessage()));
    }

    /** 当前资源状态冲突（如重复操作、状态不允许）映射为 409。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> conflict(IllegalStateException e) {
        return ResponseEntity.status(409).body(Map.of("error", e.getMessage() == null ? "当前状态不允许该操作" : e.getMessage()));
    }
}
