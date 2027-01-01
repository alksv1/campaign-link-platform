package com.alksv1.campaignlink.shortlink.exception;

public class RouteBacksourceOverloadedException extends RuntimeException {

    public static final String DEFAULT_MESSAGE = "Route backsource overloaded, please retry later";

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

    public String getShortCode() {
        return shortCode;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
