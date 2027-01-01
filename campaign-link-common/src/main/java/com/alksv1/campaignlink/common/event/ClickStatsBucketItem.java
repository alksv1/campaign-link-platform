package com.alksv1.campaignlink.common.event;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

public record ClickStatsBucketItem(
        String shortCode,
        String bizId,
        LocalDateTime statMinute,
        String deviceType,
        String browserType,
        long clickCount
) {

    public static final String UNKNOWN_DIMENSION = "UNKNOWN";
    public static final int MAX_SHORT_CODE_LENGTH = 64;
    public static final int MAX_BIZ_ID_LENGTH = 128;
    public static final int MAX_DIMENSION_LENGTH = 32;

    public ClickStatsBucketItem {
        shortCode = requireBoundedText(shortCode, "shortCode", MAX_SHORT_CODE_LENGTH);
        bizId = requireBoundedText(bizId, "bizId", MAX_BIZ_ID_LENGTH);
        if (statMinute == null) {
            throw new IllegalArgumentException("statMinute must not be null");
        }
        statMinute = statMinute.truncatedTo(ChronoUnit.MINUTES);
        deviceType = normalizeDimension(deviceType);
        browserType = normalizeDimension(browserType);
        if (clickCount <= 0) {
            throw new IllegalArgumentException("clickCount must be positive");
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

    private static String normalizeDimension(String value) {
        if (value == null || value.isBlank()) {
            return UNKNOWN_DIMENSION;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.length() <= MAX_DIMENSION_LENGTH) {
            return normalized;
        }
        int endIndex = MAX_DIMENSION_LENGTH;
        if (Character.isHighSurrogate(normalized.charAt(endIndex - 1))) {
            endIndex--;
        }
        return normalized.substring(0, endIndex);
    }
}
