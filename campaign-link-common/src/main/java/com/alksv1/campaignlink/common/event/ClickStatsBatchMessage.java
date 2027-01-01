package com.alksv1.campaignlink.common.event;

import java.time.Instant;
import java.util.List;

public record ClickStatsBatchMessage(
        String batchId,
        String appId,
        String bizType,
        Instant emittedAt,
        List<ClickStatsBucketItem> items
) {

    public static final int MAX_ID_LENGTH = 64;

    public ClickStatsBatchMessage {
        batchId = requireBoundedText(batchId, "batchId", MAX_ID_LENGTH);
        appId = requireBoundedText(appId, "appId", MAX_ID_LENGTH);
        bizType = requireBoundedText(bizType, "bizType", MAX_ID_LENGTH);
        if (emittedAt == null) {
            throw new IllegalArgumentException("emittedAt must not be null");
        }
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("items must not be null or empty");
        }
        for (ClickStatsBucketItem item : items) {
            if (item == null) {
                throw new IllegalArgumentException("items must not contain null elements");
            }
        }
        items = List.copyOf(items);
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
