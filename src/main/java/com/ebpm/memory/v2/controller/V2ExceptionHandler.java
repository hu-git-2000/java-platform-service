package com.ebpm.memory.v2.controller;

import com.ebpm.memory.v2.model.V2Dtos.ErrorDto;
import com.ebpm.memory.v2.service.V2ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.UUID;

/**
 * 统一拦截 V2 控制器异常，确保输出严格匹配 openapi-v2.json Error Schema 且不含堆栈。
 */
@RestControllerAdvice(basePackages = "com.ebpm.memory.v2.controller")
public class V2ExceptionHandler {

    @ExceptionHandler(V2ApiException.class)
    public ResponseEntity<ErrorDto> handleV2Api(V2ApiException ex) {
        return ResponseEntity.status(ex.getStatus()).body(
                new ErrorDto(ex.getCode(), safeMsg(ex.getMessage()), ex.isRetryable(), UUID.randomUUID())
        );
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ErrorDto> handleBadInput(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                new ErrorDto("INVALID_REQUEST", "请求格式或参数不合法", false, UUID.randomUUID())
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorDto> handleUnexpected(Exception ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ErrorDto("INTERNAL_ERROR", "平台服务处理失败，请稍后重试", true, UUID.randomUUID())
        );
    }

    private static String safeMsg(String msg) {
        if (msg == null || msg.isBlank()) {
            return "请求处理失败";
        }
        return msg.length() > 256 ? msg.substring(0, 256) : msg;
    }
}
