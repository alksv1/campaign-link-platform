package com.alksv1.campaignlink.common.api;

import java.time.Instant;
import java.util.Objects;

public record ApiResponse<T>(
        String code,
        String message,
        T data,
        String requestId,
        Instant timestamp
) {

    public static final String OK_CODE = "OK";
    public static final String OK_MESSAGE = "OK";

    public static <T> ApiResponse<T> ok(T data) {
        return ok(data, null);
    }

    public static <T> ApiResponse<T> ok(T data, String requestId) {
        return new ApiResponse<>(OK_CODE, OK_MESSAGE, data, requestId, Instant.now());
    }

    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message) {
        return error(errorCode, message, null, null);
    }

    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message, String requestId) {
        return error(errorCode, message, null, requestId);
    }

    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message, T data, String requestId) {
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        String resolvedMessage = (message == null || message.isBlank()) ? errorCode.defaultMessage() : message;
        return new ApiResponse<>(errorCode.name(), resolvedMessage, data, requestId, Instant.now());
    }
}
