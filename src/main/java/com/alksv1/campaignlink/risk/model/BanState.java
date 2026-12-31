package com.alksv1.campaignlink.risk.model;

import java.time.Instant;

/**
 * 单调版本号保护的活动风控封禁态快照。
 */
public record BanState(
        long campaignId,
        boolean blocked,
        long banVersion,
        String reason,
        Instant updatedAt
) {
    public BanState {
        if (banVersion < 0L) {
            throw new IllegalArgumentException("banVersion must not be negative");
        }
    }
}
