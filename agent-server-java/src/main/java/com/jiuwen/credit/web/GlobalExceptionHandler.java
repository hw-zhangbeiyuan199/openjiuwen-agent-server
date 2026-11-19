package com.jiuwen.credit.web;

import com.jiuwen.credit.service.SurveyExecutionException;
import com.jiuwen.credit.service.SurveyTimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** REST 统一异常处理（对齐 Python 版 HTTPException 语义）。 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return respond(HttpStatus.BAD_REQUEST, message);
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(
            org.springframework.http.converter.HttpMessageNotReadableException e) {
        return respond(HttpStatus.BAD_REQUEST, "请求体不是合法 JSON: " + e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException e) {
        return respond(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(SurveyTimeoutException.class)
    public ResponseEntity<Map<String, Object>> handleTimeout(SurveyTimeoutException e) {
        return respond(HttpStatus.GATEWAY_TIMEOUT, e.getMessage());
    }

    @ExceptionHandler(SurveyExecutionException.class)
    public ResponseEntity<Map<String, Object>> handleExecution(SurveyExecutionException e) {
        log.error("调查执行失败", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception e) {
        log.error("未预期异常", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, "调查执行失败: " + e.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> respond(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message == null ? "内部错误" : message);
        return ResponseEntity.status(status).body(body);
    }
}
