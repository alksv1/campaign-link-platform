package com.alksv1.campaignlink.shortlink.exception;

import com.alksv1.campaignlink.common.api.ErrorCode;

import java.time.LocalDateTime;
import java.util.Objects;

public class RedirectUnavailableException extends RuntimeException {

    private final ErrorCode errorCode;

    public RedirectUnavailableException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public static RedirectUnavailableException blocked() {
        return new RedirectUnavailableException(ErrorCode.SHORT_LINK_BLOCKED, "Short link is blocked by policy");
    }

    public static RedirectUnavailableException disabled() {
        return new RedirectUnavailableException(ErrorCode.SHORT_LINK_DISABLED, "Short link is disabled");
    }

    public static RedirectUnavailableException notStarted(LocalDateTime validFrom) {
        return new RedirectUnavailableException(
                ErrorCode.SHORT_LINK_NOT_STARTED,
                "Short link is not active until " + validFrom
        );
    }

    public static RedirectUnavailableException expired(LocalDateTime validUntil) {
        return new RedirectUnavailableException(
                ErrorCode.SHORT_LINK_EXPIRED,
                "Short link expired at " + validUntil
        );
    }
}
