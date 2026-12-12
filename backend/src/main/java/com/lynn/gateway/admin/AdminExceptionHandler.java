package com.lynn.gateway.admin;

import com.lynn.gateway.common.GatewayException;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** 管理接口的错误统一返回 {@code {"error": "..."}}，前端可以直接展示原因。 */
@RestControllerAdvice(basePackageClasses = AdminExceptionHandler.class)
public class AdminExceptionHandler {

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, String>> onGateway(GatewayException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", e.getMessage()));
    }

    /** 查询参数格式不对，比如 traceId 不是 UUID。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> onTypeMismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getName() + " has an invalid format: " + e.getValue()));
    }

    /** JSON 请求体语法或字段类型非法。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> onUnreadable() {
        return ResponseEntity.badRequest().body(Map.of("error", "请求体 JSON 格式或字段类型非法"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> onInvalid(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }
}
