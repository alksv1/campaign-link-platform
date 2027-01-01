package com.alksv1.campaignlink.shortlink.dto;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

public record BatchSyncShortLinkCommand(
        ShortLinkStatus defaultStatus,
        String defaultStatusReason,
        List<StatusGroupOverride> overrides,
        boolean updateValidityWindow,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        long syncVersion,
        String trigger
) {

    public BatchSyncShortLinkCommand {
        Objects.requireNonNull(defaultStatus, "defaultStatus must not be null");
        if (syncVersion < 0L) {
            throw new IllegalArgumentException("syncVersion must be >= 0");
        }
        defaultStatusReason = normalizeOptional(defaultStatusReason);
        overrides = overrides == null ? List.of() : List.copyOf(overrides);
        trigger = (trigger == null || trigger.isBlank()) ? "batch_sync" : trigger.trim();
    }

    public static BatchSyncShortLinkCommand uniform(
            ShortLinkStatus status,
            String statusReason,
            boolean updateValidityWindow,
            LocalDateTime validFrom,
            LocalDateTime validUntil,
            long syncVersion,
            String trigger
    ) {
        return new BatchSyncShortLinkCommand(
                status,
                statusReason,
                List.of(),
                updateValidityWindow,
                validFrom,
                validUntil,
                syncVersion,
                trigger
        );
    }

    private static String normalizeOptional(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    public record StatusGroupOverride(
            ShortLinkStatus status,
            String statusReason,
            List<String> shortCodes
    ) {

        public StatusGroupOverride {
            Objects.requireNonNull(status, "status must not be null");
            statusReason = normalizeOptional(statusReason);
            shortCodes = shortCodes == null
                    ? List.of()
                    : shortCodes.stream()
                            .filter(code -> code != null && !code.isBlank())
                            .distinct()
                            .toList();
        }
    }
}
