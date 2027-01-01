package com.alksv1.campaignlink.shortlink.dto;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

import java.time.LocalDateTime;
import java.util.Objects;

public record CreateShortLinkCommand(
        String targetUrl,
        ShortLinkStatus status,
        String statusReason,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        String appId,
        String bizType,
        String bizId,
        long syncVersion
) {

    public static final String DEFAULT_APP_ID = "campaign-link";

    public CreateShortLinkCommand {
        Objects.requireNonNull(status, "status must not be null");
        if (bizType == null || bizType.isBlank()) {
            throw new IllegalArgumentException("bizType must not be blank");
        }
        if (bizId == null || bizId.isBlank()) {
            throw new IllegalArgumentException("bizId must not be blank");
        }
        if (syncVersion < 0L) {
            throw new IllegalArgumentException("syncVersion must be >= 0");
        }
        appId = (appId == null || appId.isBlank()) ? DEFAULT_APP_ID : appId.trim();
        bizType = bizType.trim();
        bizId = bizId.trim();
        statusReason = normalizeOptional(statusReason);
    }

    private static String normalizeOptional(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
