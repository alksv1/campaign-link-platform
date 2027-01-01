package com.alksv1.campaignlink.common.api;

public enum ErrorCode {
    INVALID_REQUEST(400, "Invalid request"),
    UNAUTHORIZED(401, "Unauthorized"),
    FORBIDDEN(403, "Forbidden"),
    INTERNAL_AUTH_FAILED(401, "Internal authentication failed"),
    SHORT_LINK_NOT_FOUND(404, "Short link not found"),
    SHORT_LINK_DISABLED(410, "Short link is disabled"),
    SHORT_LINK_BLOCKED(410, "Short link is blocked by policy"),
    SHORT_LINK_NOT_STARTED(410, "Short link is not active yet"),
    SHORT_LINK_EXPIRED(410, "Short link has expired"),
    REDIRECT_UNAVAILABLE(503, "Redirect temporarily unavailable"),
    CAMPAIGN_NOT_FOUND(404, "Campaign not found"),
    CAMPAIGN_CONFLICT(409, "Campaign state conflict"),
    INTERNAL_ERROR(500, "Internal server error");

    private final int httpStatus;
    private final String defaultMessage;

    ErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
