package com.hmdp.support.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.http.converter.HttpMessageNotReadableException;
import java.util.Map;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);
    @ExceptionHandler(SupportException.class)
    ResponseEntity<?> known(SupportException error) {
        return ResponseEntity.status(error.status()).body(Map.of("code", error.code(), "message", error.getMessage()));
    }
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class, IllegalArgumentException.class})
    ResponseEntity<?> invalid(Exception ignored) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_INPUT", "message", "输入格式或内容不符合要求"));
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception error) {
        // Deliberately exclude provider payloads, credential-bearing headers and user text.
        log.error("Unhandled support failure: {}", error.getClass().getSimpleName());
        return ResponseEntity.internalServerError().body(Map.of("code", "INTERNAL_ERROR", "message", "服务暂时无法完成，请稍后重试"));
    }
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    ResponseEntity<?> missingResource(Exception ignored) {
        return ResponseEntity.status(404).body(Map.of("code","NOT_FOUND","message","未找到请求的资源"));
    }
}
