package com.alksv1.campaignlink.common.event;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;

import java.time.Instant;
import java.time.LocalDateTime;

public record BizPolicySyncMessage(
        String eventId,
        String appId,
        String bizType,
        String bizId,
        long syncVersion,
        ShortLinkPolicyStatus policyStatus,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        boolean updateWindow,
        Instant emittedAt
) {

    public static final int MAX_ID_LENGTH = 64;
    public static final int MAX_BIZ_ID_LENGTH = 128;

    public BizPolicySyncMessage {
        eventId = requireBoundedText(eventId, "eventId", MAX_ID_LENGTH);
        appId = requireBoundedText(appId, "appId", MAX_ID_LENGTH);
        bizType = requireBoundedText(bizType, "bizType", MAX_ID_LENGTH);
        bizId = requireBoundedText(bizId, "bizId", MAX_BIZ_ID_LENGTH);
        if (syncVersion <= 0) {
            throw new IllegalArgumentException("syncVersion must be positive");
        }
        if (policyStatus == null) {
            throw new IllegalArgumentException("policyStatus must not be null");
        }
        if (updateWindow && validFrom != null && validUntil != null && validUntil.isBefore(validFrom)) {
            throw new IllegalArgumentException("validUntil must not be before validFrom");
        }
        if (emittedAt == null) {
            throw new IllegalArgumentException("emittedAt must not be null");
        }
    }

    private static String requireBoundedText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " length must not exceed " + maxLength);
        }
        return trimmed;
    }
}
