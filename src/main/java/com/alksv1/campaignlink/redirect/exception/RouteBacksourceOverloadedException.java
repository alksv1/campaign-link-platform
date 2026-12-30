package com.alksv1.campaignlink.redirect.exception;

/**
 * MySQL 路由回源并发限流触发时抛出的受控降级异常。
 * <p>
 * 由全局异常处理器统一转换为 HTTP {@code 503 Service Unavailable}，并附带
 * {@code Retry-After} 与 {@code Cache-Control: no-store} 响应头，避免无界回源打垮数据库。
 */
public class RouteBacksourceOverloadedException extends RuntimeException {

    public static final String ERROR_CODE = "ROUTE_BACKSOURCE_OVERLOADED";
    public static final String DEFAULT_MESSAGE = "路由回源负载过高，请稍后重试";

    private final String shortCode;
    private final int retryAfterSeconds;

    public RouteBacksourceOverloadedException(String shortCode, int retryAfterSeconds) {
        this(shortCode, retryAfterSeconds, DEFAULT_MESSAGE);
    }

    public RouteBacksourceOverloadedException(String shortCode, int retryAfterSeconds, String message) {
        super(message != null && !message.isBlank() ? message : DEFAULT_MESSAGE);
        if (retryAfterSeconds < 1) {
            throw new IllegalArgumentException("retryAfterSeconds must be greater than or equal to 1");
        }
        this.shortCode = shortCode;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public String getCode() {
        return ERROR_CODE;
    }

    public String getShortCode() {
        return shortCode;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
