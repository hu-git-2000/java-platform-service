package com.ebpm.memory.v2.service;

import org.springframework.http.HttpStatus;

/**
 * V2 统一业务与契约异常（映射为 openapi-v2.json Error 响应，不泄露堆栈或供应商原文）。
 */
public class V2ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final boolean retryable;

    public V2ApiException(HttpStatus status, String code, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public static V2ApiException badRequest(String code, String message) {
        return new V2ApiException(HttpStatus.BAD_REQUEST, code, message, false);
    }

    public static V2ApiException forbidden(String code, String message) {
        return new V2ApiException(HttpStatus.FORBIDDEN, code, message, false);
    }

    public static V2ApiException notFound(String message) {
        return new V2ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message, false);
    }

    public static V2ApiException conflict(String code, String message) {
        return new V2ApiException(HttpStatus.CONFLICT, code, message, false);
    }

    public static V2ApiException unprocessable(String code, String message) {
        return new V2ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, message, false);
    }

    public static V2ApiException tooManyRequests(String code, String message) {
        return new V2ApiException(HttpStatus.TOO_MANY_REQUESTS, code, message, true);
    }

    public static V2ApiException unavailable(String code, String message, boolean retryable) {
        return new V2ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, message, retryable);
    }
}
